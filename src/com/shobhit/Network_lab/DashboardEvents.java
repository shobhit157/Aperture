package com.shobhit.Network_lab;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * D1: the dashboard's events feed, shared by all server pods.
 *
 *   dashboard:events:all        list: last 100 events of any level (JSON, newest first)
 *   dashboard:events:important  list: last 100 important events only
 *   dashboard:feed              pub/sub channel: every event, as it happens
 *
 * Each event is published ONCE, by the pod where it happened. Every pod
 * listens on dashboard:feed and forwards to its own dashboard pages (Part 4).
 *
 * One event (one line of JSON):
 *   {"v":1,"ts":1795257490174,"kind":"transfer","level":"important",
 *    "state":"waiting","id":"…","from":"…","to":"…","text":"…"}
 *   kind:  join | leave | chat | transfer
 *   level: important | routine
 *   state: only for transfers (started, retrying, waiting, resumed, done, failed)
 *
 * Chat is live only: it goes to the channel but is never stored.
 * The dashboard must never break chat or transfers, so nothing here throws.
 */
public class DashboardEvents {

    public static final String FEED_CHANNEL = "dashboard:feed";
    public static final String ALL_KEY = "dashboard:events:all";
    public static final String IMPORTANT_KEY = "dashboard:events:important";
    private static final int MAX_EVENTS = 100;

    public static final String IMPORTANT = "important";
    public static final String ROUTINE = "routine";

    // KEYS[1]=all list  KEYS[2]=important list
    // ARGV: 1 json, 2 store ('1' = keep in the lists), 3 important ('1' / '0'),
    //       4 channel, 5 last index to keep (MAX_EVENTS - 1)
    // One script, so the lists and the channel never disagree.
    private static final String PUBLISH_SCRIPT =
            "if ARGV[2] == '1' then " +
            "  redis.call('LPUSH', KEYS[1], ARGV[1]) " +
            "  redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[5])) " +
            "  if ARGV[3] == '1' then " +
            "    redis.call('LPUSH', KEYS[2], ARGV[1]) " +
            "    redis.call('LTRIM', KEYS[2], 0, tonumber(ARGV[5])) " +
            "  end " +
            "end " +
            "redis.call('PUBLISH', ARGV[4], ARGV[1]) " +
            "return 1";

    private final JedisPool pool;

    public DashboardEvents(String host, int port) {
        this.pool = new JedisPool(new JedisPoolConfig(), host, port);
    }

    /** A person joined or left (kind = "join" / "leave"). Routine. */
    public void person(String kind, String user, String text) {
        publish(kind, ROUTINE, "", "", user, "", text, true);
    }

    /** A chat line: live only, never stored. */
    public void chat(String user, String text) {
        publish("chat", ROUTINE, "", "", user, "", text, false);
    }

    /** A transfer event. level = IMPORTANT or ROUTINE. */
    public void transfer(String level, String state, String id, String from, String to, String text) {
        publish("transfer", level, state, id, from, to, text, true);
    }

    /** The newest events, newest first (for a page that just opened). */
    public List<String> recent(boolean importantOnly, int count) {
        try (Jedis jedis = pool.getResource()) {
            return jedis.lrange(importantOnly ? IMPORTANT_KEY : ALL_KEY, 0, Math.max(0, count - 1));
        } catch (Exception e) {
            System.out.println("[DASHBOARD] read events failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    public void close() {
        pool.close();
    }

    private void publish(String kind, String level, String state, String id,
                         String from, String to, String text, boolean store) {
        String json = "{\"v\":1"
                + ",\"ts\":" + System.currentTimeMillis()
                + ",\"kind\":" + str(kind)
                + ",\"level\":" + str(level)
                + ",\"state\":" + str(state)
                + ",\"id\":" + str(id)
                + ",\"from\":" + str(from)
                + ",\"to\":" + str(to)
                + ",\"text\":" + str(text)
                + "}";
        try (Jedis jedis = pool.getResource()) {
            jedis.eval(PUBLISH_SCRIPT,
                    List.of(ALL_KEY, IMPORTANT_KEY),
                    List.of(json, store ? "1" : "0", IMPORTANT.equals(level) ? "1" : "0",
                            FEED_CHANNEL, String.valueOf(MAX_EVENTS - 1)));
        } catch (Exception e) {
            System.out.println("[DASHBOARD] publish failed (" + kind + "): " + e.getMessage());
        }
    }

    // JSON string with escaping (names, file names and chat come from users).
    private static String str(String s) {
        if (s == null) return "\"\"";
        if (s.length() > 300) s = s.substring(0, 300);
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