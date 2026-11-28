package com.shobhit.Network_lab;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * D1: builds the dashboard's "peers" and "stats" JSON from what is already
 * in Redis. Read-only: it never changes anything.
 *
 *   online_users_v2 + client:<name>     who is online, on which server instance
 *   transfers:active + transfer:<id>    what is moving / retrying / waiting, for whom
 *   stats:day:* / stats:hour:*          counters from Part 1
 *   transfers:history                   last 100 finished (for the direct rate)
 *
 * The building is done by plain static methods (buildPeers, buildStats), so
 * the logic can be checked without Redis. Reads are batched (pipelined):
 * about 4 round trips per refresh, not one per user.
 *
 * Numbers that don't exist yet are sent as null; the page shows "—".
 */
public class DashboardData {

    // The peer list is capped; the counts always cover everyone.
    private static final int PEER_LIST_MAX = 100;
    
    // How many finished transfers the page gets (for "Notable finished").
    private static final int FINISHED_MAX = 20;

    private final JedisPool pool;
    private final RedisClientRegistry registry;

    public DashboardData(String host, int port, RedisClientRegistry registry) {
        this.pool = new JedisPool(new JedisPoolConfig(), host, port);
        this.registry = registry;
    }

    // ---------------- kinds ----------------

    /** "admin", "bot" or "user". Bots are named after their pod (dummy-client-…) or bot-… */
    public static String kindOf(String name) {
        if (name == null) return "user";
        String n = name.toLowerCase();
        if (n.startsWith("dummy-client") || n.startsWith("bot-")) return "bot";
        if (n.startsWith("admin")) return "admin";
        return "user";
    }

    // ---------------- reading Redis ----------------

    /** Everything one refresh needs, read in a few batched round trips. */
    public static class Snapshot {
        public List<String> online = new ArrayList<>();
        public Map<String, Map<String, String>> clients = new HashMap<>();
        public List<Map<String, String>> active = new ArrayList<>();
        public Map<String, String> counters = new HashMap<>();
        public List<String> history = new ArrayList<>();
        public String date = "";
    }

    public Snapshot read() {
        Snapshot s = new Snapshot();
        s.date = TransferStore.today();
        s.online = registry.getOnlineUsers();

        List<String> counterKeys = counterKeys(s.date);
        try (Jedis jedis = pool.getResource()) {
            // Round trip 1: active ids, counters, history.
            Pipeline p = jedis.pipelined();
            Response<List<String>> ids = p.zrange(TransferStore.ACTIVE_KEY, 0, -1);
            Response<List<String>> values = p.mget(counterKeys.toArray(new String[0]));
            Response<List<String>> history = p.lrange(TransferStore.HISTORY_KEY, 0, -1);
            p.sync();

            List<String> v = values.get();
            for (int i = 0; i < counterKeys.size(); i++) {
                if (v.get(i) != null) s.counters.put(counterKeys.get(i), v.get(i));
            }
            s.history = history.get();

            // Round trip 2: every online user's record and every active transfer.
            Pipeline p2 = jedis.pipelined();
            Map<String, Response<Map<String, String>>> clientResp = new LinkedHashMap<>();
            for (String u : s.online) clientResp.put(u, p2.hgetAll("client:" + u));
            List<Response<Map<String, String>>> transferResp = new ArrayList<>();
            for (String id : ids.get()) transferResp.add(p2.hgetAll("transfer:" + id));
            p2.sync();

            for (Map.Entry<String, Response<Map<String, String>>> e : clientResp.entrySet()) {
                s.clients.put(e.getKey(), e.getValue().get());
            }
            for (Response<Map<String, String>> r : transferResp) {
                Map<String, String> t = r.get();
                if (t != null && !t.isEmpty()) s.active.add(t);
            }
        }
        return s;
    }

    public void close() {
        pool.close();
    }
    
    /**
     * D1 Part 4: everything the 2 s tick sends, from ONE read.
     * [0] = peers JSON, [1] = stats JSON, [2] = JSON array of the last
     * FINISHED_MAX finished transfers (newest first). null on a Redis error.
     */
    public String[] refresh() {
        try {
            Snapshot s = read();
            StringBuilder finished = new StringBuilder("[");
            int n = Math.min(FINISHED_MAX, s.history.size());
            for (int i = 0; i < n; i++) {
                if (i > 0) finished.append(',');
                finished.append(s.history.get(i));
            }
            finished.append(']');
            return new String[]{
                    buildPeers(s.online, s.clients, s.active, PEER_LIST_MAX),
                    buildStats(s.online, s.active, s.counters, s.history, s.date),
                    finished.toString()};
        } catch (Exception e) {
            System.out.println("[DASHBOARD] refresh failed: " + e.getMessage());
            return null;
        }
    }

    // ---------------- building peers (3b) ----------------
    
    

    /** The peers JSON for the page. Never throws: on a Redis error, null. */
    public String peersJson() {
        try {
            Snapshot s = read();
            return buildPeers(s.online, s.clients, s.active, PEER_LIST_MAX);
        } catch (Exception e) {
            System.out.println("[DASHBOARD] peers failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * {"total":N,"admins":a,"bots":b,"users":u,"offline_waited":k,
     *  "list":[{"name","kind","state","pod","waiting"}...],"more":m}
     *
     * state: online | waiting (online, a transfer of theirs is retrying or
     *        waiting) | offline_waited (not online, a transfer waits for them)
     * Peers that need a look come first, then admins, then the rest by name.
     */
    public static String buildPeers(List<String> online, Map<String, Map<String, String>> clients,
                                    List<Map<String, String>> active, int max) {
        java.util.Set<String> onlineSet = new java.util.HashSet<>(online);
        Map<String, Integer> paused = new HashMap<>();       // online peers with a paused transfer
        Map<String, Integer> waitedFor = new HashMap<>();    // offline peers someone waits for

        for (Map<String, String> t : active) {
            String state = nz(t.get("state"));
            String from = nz(t.get("from"));
            String to = nz(t.get("to"));
            if (state.equals("waiting")) {
                String who = "receiver".equals(t.get("wait_for")) ? to : from;
                if (!who.isEmpty() && !onlineSet.contains(who)) waitedFor.merge(who, 1, Integer::sum);
            }
            if (state.equals("waiting") || state.equals("retrying")) {
                if (onlineSet.contains(from)) paused.merge(from, 1, Integer::sum);
                if (onlineSet.contains(to)) paused.merge(to, 1, Integer::sum);
            }
        }

        List<String[]> rows = new ArrayList<>(); // name, kind, state, pod, waiting
        int admins = 0, bots = 0, users = 0;
        for (String u : online) {
            String kind = kindOf(u);
            if (kind.equals("admin")) admins++;
            else if (kind.equals("bot")) bots++;
            else users++;
            Map<String, String> c = clients.get(u);
            String pod = c == null ? "" : nz(c.get("instanceId"));
            int n = paused.getOrDefault(u, 0);
            rows.add(new String[]{u, kind, n > 0 ? "waiting" : "online", pod, String.valueOf(n)});
        }
        for (Map.Entry<String, Integer> e : waitedFor.entrySet()) {
            rows.add(new String[]{e.getKey(), kindOf(e.getKey()), "offline_waited", "",
                    String.valueOf(e.getValue())});
        }

        rows.sort((a, b) -> {
            int ra = rank(a[2], a[1]);
            int rb = rank(b[2], b[1]);
            return ra != rb ? Integer.compare(ra, rb) : a[0].compareTo(b[0]);
        });

        StringBuilder list = new StringBuilder();
        int shown = Math.min(max, rows.size());
        for (int i = 0; i < shown; i++) {
            String[] r = rows.get(i);
            if (i > 0) list.append(',');
            list.append("{\"name\":").append(str(r[0]))
                .append(",\"kind\":").append(str(r[1]))
                .append(",\"state\":").append(str(r[2]))
                .append(",\"pod\":").append(str(r[3]))
                .append(",\"waiting\":").append(r[4]).append('}');
        }
        return "{\"total\":" + online.size()
                + ",\"admins\":" + admins + ",\"bots\":" + bots + ",\"users\":" + users
                + ",\"offline_waited\":" + waitedFor.size()
                + ",\"list\":[" + list + "]"
                + ",\"more\":" + (rows.size() - shown) + "}";
    }

    // Order: needs a look first, then admins, then everyone else.
    private static int rank(String state, String kind) {
        if (state.equals("offline_waited")) return 0;
        if (state.equals("waiting")) return 1;
        if (kind.equals("admin")) return 2;
        return 3;
    }

    // ---------------- building stats (3c) ----------------
    

    /** The stats JSON for the page. Never throws: on a Redis error, null. */
    public String statsJson() {
        try {
            Snapshot s = read();
            return buildStats(s.online, s.active, s.counters, s.history, s.date);
        } catch (Exception e) {
            System.out.println("[DASHBOARD] stats failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * {"online":{"total","admins","bots","users"},
     *  "active":{"total","moving","retrying","waiting"},
     *  "today":{"date","done","failed","expired","peer_left","other","resumed"},
     *  "all_time":{"done","failed"},
     *  "direct":{"window":"last 100","done","direct","relay","pct"},
     *  "hours":{"done":[24],"failed":[24]},
     *  "resumed_bytes":null,"pods":null}
     */
    public static String buildStats(List<String> online, List<Map<String, String>> active,
                                    Map<String, String> counters, List<String> history, String date) {
        int admins = 0, bots = 0, users = 0;
        for (String u : online) {
            String k = kindOf(u);
            if (k.equals("admin")) admins++;
            else if (k.equals("bot")) bots++;
            else users++;
        }

        int moving = 0, retrying = 0, waiting = 0;
        for (Map<String, String> t : active) {
            String st = nz(t.get("state"));
            if (st.equals("retrying")) retrying++;
            else if (st.equals("waiting")) waiting++;
            else if (st.equals("started") || st.equals("moving")) moving++;
        }

        // Direct rate over the done transfers still in the history (last 100 finished).
        int done = 0, direct = 0, relay = 0;
        for (String h : history) {
            if (!"done".equals(field(h, "result"))) continue;
            done++;
            String path = field(h, "path");
            if ("direct".equals(path)) direct++;
            else if ("relay".equals(path)) relay++;
        }
        String pct = (direct + relay) == 0 ? "null"
                : String.valueOf(Math.round(100.0 * direct / (direct + relay)));

        String day = "stats:day:" + date + ":";
        StringBuilder hd = new StringBuilder(), hf = new StringBuilder();
        for (int h = 0; h < 24; h++) {
            String hh = String.format("%02d", h);
            if (h > 0) { hd.append(','); hf.append(','); }
            hd.append(num(counters.get("stats:hour:" + date + ":" + hh + ":done")));
            hf.append(num(counters.get("stats:hour:" + date + ":" + hh + ":failed")));
        }

        return "{\"online\":{\"total\":" + online.size() + ",\"admins\":" + admins
                + ",\"bots\":" + bots + ",\"users\":" + users + "}"
                + ",\"active\":{\"total\":" + active.size() + ",\"moving\":" + moving
                + ",\"retrying\":" + retrying + ",\"waiting\":" + waiting + "}"
                + ",\"today\":{\"date\":" + str(date)
                + ",\"done\":" + num(counters.get(day + "done"))
                + ",\"failed\":" + num(counters.get(day + "failed"))
                + ",\"expired\":" + num(counters.get(day + "failed:expired"))
                + ",\"peer_left\":" + num(counters.get(day + "failed:peer_left"))
                + ",\"other\":" + num(counters.get(day + "failed:other"))
                + ",\"resumed\":" + num(counters.get(day + "done:resumed")) + "}"
                + ",\"all_time\":{\"done\":" + num(counters.get("stats:done"))
                + ",\"failed\":" + num(counters.get("stats:failed")) + "}"
                + ",\"direct\":{\"window\":\"last 100\",\"done\":" + done
                + ",\"direct\":" + direct + ",\"relay\":" + relay + ",\"pct\":" + pct + "}"
                + ",\"hours\":{\"done\":[" + hd + "],\"failed\":[" + hf + "]}"
                + ",\"resumed_bytes\":null,\"pods\":null}";
    }

    // Every counter key one refresh reads (today's day + hour counters, all-time).
    static List<String> counterKeys(String date) {
        List<String> keys = new ArrayList<>();
        String day = "stats:day:" + date + ":";
        for (String k : new String[]{"done", "failed", "failed:expired", "failed:peer_left",
                "failed:other", "done:resumed"}) {
            keys.add(day + k);
        }
        keys.add("stats:done");
        keys.add("stats:failed");
        for (int h = 0; h < 24; h++) {
            String hh = String.format("%02d", h);
            keys.add("stats:hour:" + date + ":" + hh + ":done");
            keys.add("stats:hour:" + date + ":" + hh + ":failed");
        }
        return keys;
    }

    // ---------------- helpers ----------------

    // "result":"done" from one history line (written by cjson, no spaces).
    private static final Pattern FIELD = Pattern.compile("\"(\\w+)\":\"([^\"]*)\"");

    static String field(String json, String key) {
        if (json == null) return "";
        Matcher m = FIELD.matcher(json);
        while (m.find()) {
            if (m.group(1).equals(key)) return m.group(2);
        }
        return "";
    }

    private static long num(String s) {
        try {
            return s == null || s.isEmpty() ? 0 : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // JSON string with escaping (names come from users).
    private static String str(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}