package pl.tiklive;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class TikLive extends JavaPlugin {

    // [opóźnienie[xPOWTÓRZENIA/CO_ILE]|]komenda
    private static final Pattern CMD = Pattern.compile("^(\\d+)(?:x(\\d+)/(\\d+))?\\|(.*)$");

    private static class Ev {
        final int coins;
        final String name;
        final List<String> cmds;

        Ev(int coins, String name, List<String> cmds) {
            this.coins = coins;
            this.name = name;
            this.cmds = cmds;
        }
    }

    private final Object lock = new Object();
    private final List<Ev> events = new ArrayList<>();
    private final Set<Integer> fired = new HashSet<>();
    private final Map<String, Long> donors = new LinkedHashMap<>();
    private long coins, likes, endMs, lastGiftAt;
    private String lastNick = "-";
    private String lastGift = "-";
    private HttpServer http;
    private ExecutorService pool;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "overlay.html").exists()) {
            saveResource("overlay.html", false);
        }
        loadEvents();
        synchronized (lock) {
            loadState();
        }
        startHttp();
        getLogger().info("TikLive gotowy. Zdarzeń: " + events.size());
    }

    @Override
    public void onDisable() {
        if (http != null) http.stop(0);
        if (pool != null) pool.shutdownNow();
        synchronized (lock) {
            saveState();
        }
    }

    // ---------- konfiguracja ----------

    @SuppressWarnings("unchecked")
    private void loadEvents() {
        events.clear();
        for (Map<?, ?> m : getConfig().getMapList("events")) {
            Object c = m.get("coins");
            if (!(c instanceof Number)) continue;
            Object n = m.get("name");
            List<String> cmds = new ArrayList<>();
            Object raw = m.get("commands");
            if (raw instanceof List) {
                for (Object o : (List<Object>) raw) cmds.add(String.valueOf(o));
            }
            events.add(new Ev(((Number) c).intValue(), n == null ? "?" : String.valueOf(n), cmds));
        }
        events.sort(Comparator.comparingInt(e -> e.coins));
    }

    // ---------- zapis stanu ----------

    private File dataFile() {
        return new File(getDataFolder(), "data.yml");
    }

    private void saveState() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("coins", coins);
        y.set("likes", likes);
        y.set("endMs", endMs);
        y.set("lastNick", lastNick);
        y.set("lastGift", lastGift);
        y.set("lastGiftAt", lastGiftAt);
        y.set("fired", new ArrayList<>(fired));
        y.set("donorNames", new ArrayList<>(donors.keySet()));
        y.set("donorCoins", new ArrayList<>(donors.values()));
        try {
            y.save(dataFile());
        } catch (IOException e) {
            getLogger().warning("Nie udało się zapisać data.yml: " + e.getMessage());
        }
    }

    private void loadState() {
        File f = dataFile();
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        coins = y.getLong("coins");
        likes = y.getLong("likes");
        endMs = y.getLong("endMs");
        lastNick = y.getString("lastNick", "-");
        lastGift = y.getString("lastGift", "-");
        lastGiftAt = y.getLong("lastGiftAt");
        fired.clear();
        fired.addAll(y.getIntegerList("fired"));
        donors.clear();
        List<String> names = y.getStringList("donorNames");
        List<Long> amounts = y.getLongList("donorCoins");
        for (int i = 0; i < names.size() && i < amounts.size(); i++) donors.put(names.get(i), amounts.get(i));
    }

    // ---------- logika prezentów ----------

    private void gift(String nick, long amount, String giftName) {
        List<Ev> due = new ArrayList<>();
        synchronized (lock) {
            coins += amount;
            donors.merge(nick, amount, Long::sum);
            lastNick = nick;
            lastGift = giftName;
            lastGiftAt = System.currentTimeMillis();
            if (endMs > 0) endMs += amount * getConfig().getInt("timer.seconds-per-coin", 15) * 1000L;
            for (Ev e : events) {
                if (coins >= e.coins && fired.add(e.coins)) due.add(e);
            }
            saveState();
        }
        for (Ev e : due) runEvent(e, nick);
    }

    private String streamer() {
        String s = getConfig().getString("streamer", "");
        if (s != null && !s.isBlank()) return s.trim();
        for (Player p : Bukkit.getOnlinePlayers()) return p.getName();
        return null;
    }

    private void runEvent(Ev e, String donor) {
        String player = streamer();
        if (player == null) {
            getLogger().warning("Brak gracza online - zdarzenie '" + e.name + "' pominięte.");
            return;
        }
        for (String line : e.cmds) schedule(line, player, donor);
    }

    private void schedule(String raw, String player, String donor) {
        int delay = 0, count = 1, interval = 0;
        String cmd = raw;
        Matcher m = CMD.matcher(raw);
        if (m.matches()) {
            delay = Integer.parseInt(m.group(1));
            if (m.group(2) != null) {
                count = Integer.parseInt(m.group(2));
                interval = Integer.parseInt(m.group(3));
            }
            cmd = m.group(4);
        }
        cmd = cmd.replace("%player%", player).replace("%donor%", donor);
        List<String> out = expand(cmd, player);
        for (int k = 0; k < count; k++) {
            long when = delay + (long) k * interval;
            for (String c : out) {
                Bukkit.getScheduler().runTaskLater(this,
                        () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c), when);
            }
        }
    }

    private List<String> expand(String cmd, String player) {
        List<String> l = new ArrayList<>();
        if (cmd.startsWith("@title ")) {
            String[] p = cmd.substring(7).split(";", 2);
            l.add("title " + player + " times 10 70 20");
            if (p.length > 1) l.add("title " + player + " subtitle " + json(p[1].trim()));
            l.add("title " + player + " title " + json(p[0].trim()));
        } else if (cmd.startsWith("@say ")) {
            l.add("tellraw @a " + json(cmd.substring(5)));
        } else {
            l.add(cmd);
        }
        return l;
    }

    // ---------- komendy ----------

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!s.hasPermission("tiklive.admin")) {
            s.sendMessage("Brak uprawnień.");
            return true;
        }
        if (a.length == 0) {
            s.sendMessage("/tt gift <monety> <prezent> <nick> | like <n> | likes <n> | start | reset | fire <monety> | status | reload");
            return true;
        }
        switch (a[0].toLowerCase()) {
            case "gift": {
                long amt = a.length >= 4 ? num(a[1]) : -1;
                if (amt <= 0 || amt > 1_000_000) {
                    s.sendMessage("Użycie: /tt gift <monety> <prezent> <nick>");
                    return true;
                }
                String giftName = clean(a[2].replace('_', ' '));
                String nick = clean(String.join(" ", Arrays.copyOfRange(a, 3, a.length)));
                gift(nick, amt, giftName);
                return true;
            }
            case "like": {
                long n = a.length >= 2 ? num(a[1]) : -1;
                if (n < 0) { s.sendMessage("Użycie: /tt like <ile>"); return true; }
                synchronized (lock) { likes += n; saveState(); }
                return true;
            }
            case "likes": {
                long n = a.length >= 2 ? num(a[1]) : -1;
                if (n < 0) { s.sendMessage("Użycie: /tt likes <suma>"); return true; }
                synchronized (lock) { likes = n; saveState(); }
                return true;
            }
            case "start": {
                synchronized (lock) {
                    long sec = getConfig().getLong("timer.initial-seconds", 3600)
                            + coins * getConfig().getInt("timer.seconds-per-coin", 15);
                    endMs = System.currentTimeMillis() + sec * 1000L;
                    saveState();
                }
                s.sendMessage("Timer wystartował.");
                return true;
            }
            case "reset": {
                synchronized (lock) {
                    coins = 0; likes = 0; endMs = 0; lastGiftAt = 0;
                    lastNick = "-"; lastGift = "-";
                    donors.clear(); fired.clear();
                    saveState();
                }
                s.sendMessage("Wyzerowano.");
                return true;
            }
            case "fire": {
                long n = a.length >= 2 ? num(a[1]) : -1;
                for (Ev e : events) {
                    if (e.coins == n) {
                        runEvent(e, "Test");
                        return true;
                    }
                }
                s.sendMessage("Nie ma zdarzenia za " + n + " monet.");
                return true;
            }
            case "status": {
                synchronized (lock) {
                    s.sendMessage("Monety: " + coins + ", polubienia: " + likes + ", odpalone zdarzenia: " + fired.size() + "/" + events.size());
                }
                return true;
            }
            case "reload": {
                reloadConfig();
                loadEvents();
                s.sendMessage("Przeładowano config.");
                return true;
            }
            default:
                s.sendMessage("Nieznana podkomenda.");
                return true;
        }
    }

    private static long num(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // Nick/prezent z TikToka wchodzi do komend serwera - zostawiamy tylko bezpieczne znaki.
    private static String clean(String s) {
        String r = s.replaceAll("[^\\p{L}\\p{N} _.~\\-]", "").trim();
        if (r.length() > 24) r = r.substring(0, 24);
        return r.isEmpty() ? "Ktoś" : r;
    }

    // ---------- overlay (HTTP) ----------

    private void startHttp() {
        if (!getConfig().getBoolean("http.enabled", true)) return;
        int port = getConfig().getInt("http.port", 8080);
        try {
            http = HttpServer.create(new InetSocketAddress(port), 0);
            pool = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "TikLive-HTTP");
                t.setDaemon(true);
                return t;
            });
            http.setExecutor(pool);
            http.createContext("/state", ex ->
                    send(ex, "application/json; charset=utf-8", stateJson().getBytes(StandardCharsets.UTF_8)));
            http.createContext("/", ex -> {
                File f = new File(getDataFolder(), "overlay.html");
                send(ex, "text/html; charset=utf-8", Files.readAllBytes(f.toPath()));
            });
            http.start();
            getLogger().info("Overlay: http://IP_SERWERA:" + port + "/");
        } catch (IOException e) {
            getLogger().severe("Nie można uruchomić overlayu na porcie " + port + ": " + e.getMessage());
            http = null;
        }
    }

    private void send(HttpExchange ex, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private String stateJson() {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            int sec = getConfig().getInt("timer.seconds-per-coin", 15);
            long added = coins * sec;
            long remaining = endMs > 0
                    ? Math.max(0, (endMs - now) / 1000)
                    : getConfig().getLong("timer.initial-seconds", 3600) + added;
            Ev next = null;
            for (Ev e : events) {
                if (!fired.contains(e.coins)) { next = e; break; }
            }
            long goal = next != null ? next.coins : (events.isEmpty() ? 0 : events.get(events.size() - 1).coins);

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"coins\":").append(coins)
              .append(",\"goal\":").append(goal)
              .append(",\"next\":").append(q(next != null ? next.name : "-"))
              .append(",\"likes\":").append(likes)
              .append(",\"likesGoal\":").append(getConfig().getLong("overlay.likes-goal", 15000))
              .append(",\"remaining\":").append(remaining)
              .append(",\"added\":").append(added)
              .append(",\"secPerCoin\":").append(sec)
              .append(",\"character\":").append(q(getConfig().getString("overlay.character-name", "KLAUN")))
              .append(",\"lastNick\":").append(q(lastNick))
              .append(",\"lastGift\":").append(q(lastGift))
              .append(",\"thanks\":").append(lastGiftAt > 0 && now - lastGiftAt < 7000)
              .append(",\"donors\":[");
            List<Map.Entry<String, Long>> top = donors.entrySet().stream()
                    .sorted((x, y) -> Long.compare(y.getValue(), x.getValue()))
                    .limit(5).collect(Collectors.toList());
            for (int i = 0; i < top.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append("{\"nick\":").append(q(top.get(i).getKey()))
                  .append(",\"coins\":").append(top.get(i).getValue()).append('}');
            }
            sb.append("],\"events\":[");
            for (int i = 0; i < events.size(); i++) {
                Ev e = events.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"coins\":").append(e.coins)
                  .append(",\"name\":").append(q(e.name))
                  .append(",\"done\":").append(fired.contains(e.coins)).append('}');
            }
            return sb.append("]}").toString();
        }
    }

    private static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 32) b.append(' ');
            else b.append(ch);
        }
        return b.append('"').toString();
    }

    // tekst dla title/tellraw
    private static String json(String text) {
        return "{\"text\":" + q(text) + ",\"color\":\"red\",\"bold\":true}";
    }
}
