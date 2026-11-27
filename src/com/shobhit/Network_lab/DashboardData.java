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

    // ---------------- building peers (3b) ----------------

    // ---------------- building stats (3c) ----------------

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