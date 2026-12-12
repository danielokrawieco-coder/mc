package pl.daniel.tiklive;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.Executors;

public class TikLive extends JavaPlugin {
    private record Ev(int at, String name, List<String> cmds) {}

    private final List<Ev> events = new ArrayList<>();
    private final Set<Integer> fired = new HashSet<>();
    private final Map<String, Integer> donors = new HashMap<>();
    private final Gson gson = new Gson();
    private int coins, likes, likeGoal, secondsLeft, addedSeconds, secPerCoin;
    private boolean running;
    private String lastGift = "-", thanksNick = "", label = "";
    private long thanksId;
    private HttpServer http;
    private volatile String overlayHtml = "";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        saveResource("overlay.html", false);
        loadAll();
        getServer().getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        startHttp();
    }

    @Override
    public void onDisable() {
        if (http != null) http.stop(0);
    }

    private synchronized void loadAll() {
        reloadConfig();
        secPerCoin = getConfig().getInt("seconds-per-coin", 15);
        likeGoal = getConfig().getInt("like-goal", 15000);
        label = getConfig().getString("label", "");
        events.clear();
        for (Map<?, ?> m : getConfig().getMapList("events")) {
            int at = ((Number) m.get("at")).intValue();
            String name = String.valueOf(m.get("name"));
            List<String> cmds = new ArrayList<>();
            Object raw = m.get("commands");
            if (raw instanceof List<?> l) for (Object o : l) cmds.add(String.valueOf(o));
            events.add(new Ev(at, name, cmds));
        }
        events.sort(Comparator.comparingInt(Ev::at));
        try {
            overlayHtml = Files.readString(new File(getDataFolder(), "overlay.html").toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            getLogger().warning("Brak overlay.html: " + e.getMessage());
        }
        resetState();
    }

    private synchronized void resetState() {
        coins = 0; likes = 0; addedSeconds = 0; thanksId = 0;
        secondsLeft = getConfig().getInt("start-seconds", 3600);
        running = false; lastGift = "-"; thanksNick = "";
        fired.clear(); donors.clear();
    }

    private synchronized void tick() {
        if (running && secondsLeft > 0) {
            secondsLeft--;
            if (secondsLeft == 0) {
                running = false;
                Bukkit.broadcastMessage(ChatColor.RED + "[TikLive] Koniec czasu LIVE!");
            }
        }
    }

    private synchronized void gift(String nick, String gift, int rep, int c) {
        coins += c;
        addedSeconds += c * secPerCoin;
        secondsLeft += c * secPerCoin;
        donors.merge(nick, c, Integer::sum);
        lastGift = nick + " • " + gift + " x" + rep;
        thanksNick = nick;
        thanksId++;
        for (Ev e : events) if (coins >= e.at() && fired.add(e.at())) fire(e);
    }

    private void fire(Ev e) {
        String target = getConfig().getString("target-player", "");
        Player p = target.isBlank()
                ? Bukkit.getOnlinePlayers().stream().findFirst().orElse(null)
                : Bukkit.getPlayerExact(target);
        if (p == null) return;
        Bukkit.broadcastMessage(ChatColor.DARK_RED + "[TikLive] " + ChatColor.RED + e.name());
        for (String cmd : e.cmds()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%p", p.getName()));
        }
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 0) return false;
        try {
            switch (a[0].toLowerCase()) {
                case "gift" -> {
                    // /tt gift <coins> <repeat> <giftName> <nick...>
                    if (a.length < 5) return false;
                    gift(String.join(" ", Arrays.copyOfRange(a, 4, a.length)), a[3],
                            Integer.parseInt(a[2]), Integer.parseInt(a[1]));
                }
                case "like" -> { synchronized (this) { likes += Integer.parseInt(a[1]); } }
                case "start" -> {
                    synchronized (this) {
                        if (a.length > 1) secondsLeft = Integer.parseInt(a[1]);
                        running = true;
                    }
                }
                case "stop" -> { synchronized (this) { running = false; } }
                case "reset" -> resetState();
                case "reload" -> loadAll();
                case "event" -> {
                    int at = Integer.parseInt(a[1]);
                    events.stream().filter(e -> e.at() == at).findFirst().ifPresent(this::fire);
                }
                default -> { return false; }
            }
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException ex) {
            s.sendMessage(ChatColor.RED + "Błędne argumenty komendy.");
        }
        return true;
    }

    private void startHttp() {
        try {
            http = HttpServer.create(new InetSocketAddress(getConfig().getInt("overlay-port", 8765)), 0);
            http.createContext("/", ex -> send(ex, "text/html; charset=utf-8", overlayHtml));
            http.createContext("/state", ex -> send(ex, "application/json; charset=utf-8", stateJson()));
            http.setExecutor(Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "TikLive-http");
                t.setDaemon(true);
                return t;
            }));
            http.start();
            getLogger().info("Overlay: http://IP_SERWERA:" + getConfig().getInt("overlay-port", 8765) + "/");
        } catch (IOException e) {
            getLogger().severe("Nie można uruchomić overlayu HTTP: " + e.getMessage());
        }
    }

    private void send(HttpExchange ex, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, b.length);
        try (var os = ex.getResponseBody()) { os.write(b); }
    }

    private synchronized String stateJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("top", donors.entrySet().stream()
                .sorted((x, y) -> y.getValue() - x.getValue()).limit(5)
                .map(en -> Map.<String, Object>of("name", en.getKey(), "coins", en.getValue())).toList());
        Ev next = events.stream().filter(e -> e.at() > coins).findFirst()
                .orElse(events.isEmpty() ? null : events.get(events.size() - 1));
        m.put("nextAt", next == null ? 0 : next.at());
        m.put("nextName", next == null ? "-" : next.name());
        m.put("events", events.stream()
                .map(e -> Map.<String, Object>of("at", e.at(), "name", e.name(), "done", coins >= e.at())).toList());
        m.put("coins", coins);
        m.put("likes", likes);
        m.put("likeGoal", likeGoal);
        m.put("lastGift", lastGift);
        m.put("secondsLeft", secondsLeft);
        m.put("addedSeconds", addedSeconds);
        m.put("secPerCoin", secPerCoin);
        m.put("thanksNick", thanksNick);
        m.put("thanksId", thanksId);
        m.put("label", label);
        return gson.toJson(m);
    }
}
