package com.shobhit.Network_lab;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Mesh v2 S3: transfer state in Redis — the single source of truth for all
 * server pods (see docs/decisions/003-redis-transfer-state.md).
 *
 *   transfer:<id>      hash: from, to, state, path, pct, reason, created_at, updated_at
 *                      B3b: + wait_until, wait_reason while state = waiting
 *                           + retry ("2/3") while state = retrying
 *                      B3c: + wait_for ("sender" | "receiver") while waiting
 *                      F6:  + both_off_since (ms) while sender AND receiver are offline
 *   transfers:active   sorted set: active ids, score = updated_at (ms)
 *   mesh:changed       pub/sub channel: "<id>" whenever a transfer changes
 *
 * States: started -> moving -> done | failed
 *         B3b: moving -> retrying (peer-app's quick tries) -> waiting
 *              (sender gone, receiver keeps its chunks) -> moving (resumed)
 *         B3c: receiver gone (after the 30 s grace) -> waiting for receiver
 *              until created_at + TTL -> moving when it is back, or failed
 *              (expired) by the sweeper
 *
 * Every change is ONE Lua script, so it is atomic even when several pods
 * write the same transfer at the same moment.
 */
public class TransferStore {

    public static final String ACTIVE_KEY = "transfers:active";
    public static final String CHANGED_CHANNEL = "mesh:changed";

    // A finished transfer's record stays this long (the mesh shows it ~10 s).
    private static final int FINISHED_TTL_SECONDS = 30;
    // Safety net: a record nobody touches for a day is removed anyway.
    private static final int RECORD_MAX_TTL_SECONDS = 86_400;

    // D1: history for the dashboard. The 30 s records above vanish, these stay.
    //   stats:done, stats:failed                 all-time counters
    //   stats:done:<path>                        done per path (direct / relay)
    //   stats:done:resumed                       done after at least one pause
    //   stats:failed:<kind>                      failed per kind (expired / peer_left / other)
    //   stats:day:<date>:done|failed[:<kind>]    same for one day (kept 8 days)
    //   stats:hour:<date>:<HH>:done|failed       per hour, for "Today by hour" (kept 8 days)
    //   transfers:history                        last 100 finished transfers (JSON)
    //   offer:<id>                               name + size from FILE_REQUEST until accepted
    public static final String HISTORY_KEY = "transfers:history";
    private static final int HISTORY_MAX = 100;
    private static final int DAY_TTL_SECONDS = 8 * 86_400;
    private static final int OFFER_TTL_SECONDS = 3_600;
    // "Today" for the Failed-today tile, in my time zone (pods run in UTC).
    private static final ZoneId DAY_ZONE =
            ZoneId.of(System.getenv().getOrDefault("DASHBOARD_TZ", "Asia/Kolkata"));

    /** Result of applying an event. */
    public enum Result {
        IGNORED,    // unknown id, not a participant, already final, or no change
        CHANGED,    // state updated (path / progress / retrying / waiting / started)
        DONE,       // this call made it done — count it (exactly once)
        FAILED,     // this call made it failed — count it (exactly once)
        RESUMED,    // D1: moving again after retrying / waiting
        PAUSED      // F2: first 'waiting' of a pause (send the dashboard event once)
    }

    // Current time in ms from Redis's own clock, so pod clocks never matter.
    private static final String NOW_MS =
            "local t = redis.call('TIME') " +
            "local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) ";

    // D1: runs inside APPLY / SILENT_FAIL at the moment a transfer becomes
    // done or failed. Those scripts do that only once per transfer, so every
    // counter here goes up exactly once, even with several pods.
    // finish(key, result, day, hour, now): result = 'done' | 'failed',
    // day = "2026-10-24", hour = "15"
    private static final String FINISH_FN =
            "local function finish(key, result, day, hour, now) " +
            "  local t = redis.call('HMGET', key, 'id', 'from', 'to', 'path', 'reason', " +
            "    'name', 'size', 'created_at', 'pauses') " +
            "  local pauses = tonumber(t[9]) or 0 " +
            "  local kind = '' " +
            "  if result == 'failed' then " +
            "    local r = string.lower(t[5] or '') " +
            "    if string.find(r, 'expired', 1, true) or string.find(r, 'did not come back', 1, true) then " +
            "      kind = 'expired' " +
            "    elseif string.find(r, 'left', 1, true) or string.find(r, 'offline', 1, true) then " +
            "      kind = 'peer_left' " +
            "    else " +
            "      kind = 'other' " +
            "    end " +
            "  end " +
            "  local dayKey = 'stats:day:' .. day .. ':' " +
            "  redis.call('INCR', 'stats:' .. result) " +
            "  redis.call('INCR', dayKey .. result) " +
            "  redis.call('EXPIRE', dayKey .. result, " + DAY_TTL_SECONDS + ") " +
            "  local hourKey = 'stats:hour:' .. day .. ':' .. hour .. ':' .. result " +
            "  redis.call('INCR', hourKey) " +
            "  redis.call('EXPIRE', hourKey, " + DAY_TTL_SECONDS + ") " +
            "  if result == 'done' and t[4] and t[4] ~= '' then " +
            "    redis.call('INCR', 'stats:done:' .. t[4]) " +
            "  end " +
            // Done after at least one pause = survived a drop (Resumed tile).
            "  if result == 'done' and pauses > 0 then " +
            "    redis.call('INCR', 'stats:done:resumed') " +
            "    redis.call('INCR', dayKey .. 'done:resumed') " +
            "    redis.call('EXPIRE', dayKey .. 'done:resumed', " + DAY_TTL_SECONDS + ") " +
            "  end " +
            "  if kind ~= '' then " +
            "    redis.call('INCR', 'stats:failed:' .. kind) " +
            "    redis.call('INCR', dayKey .. 'failed:' .. kind) " +
            "    redis.call('EXPIRE', dayKey .. 'failed:' .. kind, " + DAY_TTL_SECONDS + ") " +
            "  end " +
            "  local created = tonumber(t[8]) or now " +
            "  redis.call('LPUSH', '" + HISTORY_KEY + "', cjson.encode({ " +
            "    id = t[1] or '', from = t[2] or '', to = t[3] or '', result = result, " +
            "    path = t[4] or '', reason = t[5] or '', kind = kind, name = t[6] or '', " +
            "    size = tonumber(t[7]) or 0, pauses = pauses, " +
            "    finished_at = now, duration_ms = now - created })) " +
            "  redis.call('LTRIM', '" + HISTORY_KEY + "', 0, " + (HISTORY_MAX - 1) + ") " +
            "end ";

    // KEYS[1]=transfer:<id>  KEYS[2]=transfers:active  KEYS[3]=offer:<id> (D1)
    // ARGV: 1 id, 2 from, 3 to, 4 maxTtl, 5 channel
    // Returns 1 if created, 0 if it already existed.
    private static final String START_SCRIPT =
            NOW_MS +
            "if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end " +
            // D1: name + size saved at FILE_REQUEST (maybe by another pod).
            "local name = redis.call('HGET', KEYS[3], 'name') or '' " +
            "local size = redis.call('HGET', KEYS[3], 'size') or '0' " +
            "redis.call('DEL', KEYS[3]) " +
            "redis.call('HSET', KEYS[1], 'id', ARGV[1], 'from', ARGV[2], 'to', ARGV[3], " +
            "  'state', 'started', 'path', '', 'pct', '0', 'reason', '', " +
            "  'name', name, 'size', size, " +
            "  'created_at', now, 'updated_at', now) " +
            "redis.call('EXPIRE', KEYS[1], ARGV[4]) " +
            "redis.call('ZADD', KEYS[2], now, ARGV[1]) " +
            "redis.call('PUBLISH', ARGV[5], ARGV[1]) " +
            "return 1";

    // KEYS[1]=transfer:<id>  KEYS[2]=transfers:active
    // ARGV: 1 id, 2 event (path|progress|retrying|waiting|receiver_left|done|failed),
    //       3 path, 4 pct, 5 reason (for retrying: "n/3"), 6 finishedTtl, 7 channel,
    //       8 user ('' = server itself), 9 waitSecs ('waiting': seconds from now;
    //       'receiver_left': the TTL, counted from created_at), 10 day, 11 hour (D1)
    // Returns 0 ignored, 1 changed, 2 became done, 3 became failed, 4 resumed (D1),
    //         5 paused (F2: the FIRST 'waiting' of a pause; repeats return 1).
    private static final String APPLY_SCRIPT =
            NOW_MS + FINISH_FN +
            "local state = redis.call('HGET', KEYS[1], 'state') " +
            "if not state then return 0 end " +
            "if state == 'done' or state == 'failed' then return 0 end " +
            // Only the two people in a transfer may change it.
            "if ARGV[8] ~= '' then " +
            "  local from = redis.call('HGET', KEYS[1], 'from') " +
            "  local to = redis.call('HGET', KEYS[1], 'to') " +
            "  if ARGV[8] ~= from and ARGV[8] ~= to then return 0 end " +
            "end " +
            "local ev = ARGV[2] " +
            "local publish = true " +
            // F2: true only for the first 'waiting' of a pause (not the per-minute repeats).
            "local newPause = false " +
            "if ev == 'path' then " +
            "  if ARGV[3] == '' then return 0 end " +
            // Both sides report the same path: second report only refreshes the time.
            "  if state == 'moving' and redis.call('HGET', KEYS[1], 'path') == ARGV[3] then " +
            "    publish = false " +
            "  end " +
            "  redis.call('HSET', KEYS[1], 'state', 'moving', 'path', ARGV[3], 'updated_at', now) " +
            // B3b: moving again after retrying/waiting (same transfer id, resumed).
            "  redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "elseif ev == 'progress' then " +
            "  redis.call('HSET', KEYS[1], 'state', 'moving', 'pct', ARGV[4], 'updated_at', now) " +
            "  redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "elseif ev == 'retrying' then " +
            // B3b: peer-app's quick tries (sender unreachable). Also keeps
            // the record alive for the sweeper. wait_until is kept if set.
            "  redis.call('HSET', KEYS[1], 'state', 'retrying', 'retry', ARGV[5], 'updated_at', now) " +
            "elseif ev == 'waiting' then " +
            // B3b: sender gone; receiver keeps its chunks until wait_until.
            "  newPause = state ~= 'waiting' or redis.call('HGET', KEYS[1], 'wait_for') ~= 'sender' " +
            "  local secs = tonumber(ARGV[9]) or 0 " +
            "  local wu = now + secs * 1000 " +
            "  redis.call('HSET', KEYS[1], 'state', 'waiting', 'wait_until', wu, " +
            "    'wait_reason', ARGV[5], 'wait_for', 'sender', 'updated_at', now) " +
            "  redis.call('HDEL', KEYS[1], 'retry') " +
            "elseif ev == 'receiver_left' then " +
            // B3c: only the server may send this (a client could fake it).
            // The receiver gets the same time as a sender: until
            // created_at + TTL (same clock as peer-app's own expiry).
            "  if ARGV[8] ~= '' then return 0 end " +
            "  local created = tonumber(redis.call('HGET', KEYS[1], 'created_at')) or now " +
            "  local wu = created + (tonumber(ARGV[9]) or 0) * 1000 " +
            "  if now >= wu then " +
            "    ev = 'failed' " +
            "    redis.call('HSET', KEYS[1], 'state', 'failed', 'reason', 'expired (receiver did not come back)', " +
            "      'updated_at', now) " +
            "    redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "  else " +
            "    redis.call('HSET', KEYS[1], 'state', 'waiting', 'wait_until', wu, " +
            "      'wait_reason', 'receiver offline', 'wait_for', 'receiver', 'updated_at', now) " +
            "    redis.call('HDEL', KEYS[1], 'retry') " +
            "  end " +
            "elseif ev == 'done' then " +
            "  redis.call('HSET', KEYS[1], 'state', 'done', 'pct', '100', 'updated_at', now) " +
            "  if ARGV[3] ~= '' then redis.call('HSET', KEYS[1], 'path', ARGV[3]) end " +
            "  redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "elseif ev == 'failed' then " +
            "  redis.call('HSET', KEYS[1], 'state', 'failed', 'reason', ARGV[5], 'updated_at', now) " +
            "  redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "else " +
            "  return 0 " +
            "end " +
            // D1: count a pause when a transfer STOPS moving (moving -> retrying,
            // moving -> waiting, receiver left). Retry 2/3 and 3/3, or waiting
            // after retrying, are the same pause, so they don't count again.
            "if (ev == 'retrying' or ev == 'waiting' or ev == 'receiver_left') " +
            "    and state ~= 'retrying' and state ~= 'waiting' then " +
            "  redis.call('HINCRBY', KEYS[1], 'pauses', 1) " +
            "end " +
            "if ev == 'done' or ev == 'failed' then " +
            "  redis.call('ZREM', KEYS[2], ARGV[1]) " +
            "  redis.call('EXPIRE', KEYS[1], ARGV[6]) " +
            "  finish(KEYS[1], ev, ARGV[10], ARGV[11], now) " +
            "else " +
            "  redis.call('ZADD', KEYS[2], now, ARGV[1]) " +
            "end " +
            "if publish then redis.call('PUBLISH', ARGV[7], ARGV[1]) end " +
            "if ev == 'done' then return 2 elseif ev == 'failed' then return 3 end " +
            // D1: moving again after a pause = resumed (for the dashboard).
            "if (ev == 'path' or ev == 'progress') and (state == 'retrying' or state == 'waiting') then " +
            "  return 4 " +
            "end " +
            "if newPause then return 5 end " +
            "return 1";

    // B3b: the sweeper's check, done atomically in one script so a transfer
    // that changes between "find silent ids" and "fail it" is never failed
    // by mistake.
    //
    // KEYS[1]=transfer:<id>  KEYS[2]=transfers:active
    // ARGV: 1 id, 2 silentMs, 3 waitMarginMs, 4 reason (silent),
    //       5 reason (waited too long for the sender), 6 finishedTtl, 7 channel,
    //       8 reason (waited too long for the receiver, B3c), 9 day, 10 hour (D1)
    // Returns 3 if this call failed it, else 0.
    private static final String SILENT_FAIL_SCRIPT =
            NOW_MS + FINISH_FN +
            "local state = redis.call('HGET', KEYS[1], 'state') " +
            // Record already gone (expired) or final: just drop the leftover id.
            "if (not state) or state == 'done' or state == 'failed' then " +
            "  redis.call('ZREM', KEYS[2], ARGV[1]) " +
            "  return 0 " +
            "end " +
            "local upd = tonumber(redis.call('HGET', KEYS[1], 'updated_at')) or 0 " +
            "if now - upd < tonumber(ARGV[2]) then return 0 end " +
            "local reason = ARGV[4] " +
            "if state == 'waiting' then " +
            "  local wu = tonumber(redis.call('HGET', KEYS[1], 'wait_until')) or 0 " +
            "  if now < wu + tonumber(ARGV[3]) then return 0 end " +
            "  if redis.call('HGET', KEYS[1], 'wait_for') == 'receiver' then " +
            "    reason = ARGV[8] " +
            "  else " +
            "    reason = ARGV[5] " +
            "  end " +
            "end " +
            "redis.call('HSET', KEYS[1], 'state', 'failed', 'reason', reason, 'updated_at', now) " +
            "redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry') " +
            "redis.call('ZREM', KEYS[2], ARGV[1]) " +
            "redis.call('EXPIRE', KEYS[1], ARGV[6]) " +
            "finish(KEYS[1], 'failed', ARGV[9], ARGV[10], now) " +
            "redis.call('PUBLISH', ARGV[7], ARGV[1]) " +
            "return 3";

    // F6: marks "both peers offline since now" — only if not already marked
    // (so two pods seeing it at once don't restart the timer or log it twice).
    // KEYS[1]=transfer:<id>   Returns 1 if this call marked it, else 0.
    private static final String MARK_BOTH_OFF_SCRIPT =
            NOW_MS +
            "local state = redis.call('HGET', KEYS[1], 'state') " +
            "if (not state) or state == 'done' or state == 'failed' then return 0 end " +
            "return redis.call('HSETNX', KEYS[1], 'both_off_since', now)";

    // F6: fails a transfer whose peers have both been offline for graceMs.
    // Checked atomically, so a transfer whose timer was just cleared (someone
    // came back) is never failed by mistake.
    // KEYS[1]=transfer:<id>  KEYS[2]=transfers:active
    // ARGV: 1 id, 2 graceMs, 3 reason, 4 finishedTtl, 5 channel, 6 day, 7 hour
    // Returns 3 if this call failed it, else 0.
    private static final String BOTH_OFF_FAIL_SCRIPT =
            NOW_MS + FINISH_FN +
            "local state = redis.call('HGET', KEYS[1], 'state') " +
            "if (not state) or state == 'done' or state == 'failed' then return 0 end " +
            "local since = tonumber(redis.call('HGET', KEYS[1], 'both_off_since')) " +
            "if (not since) or now - since < tonumber(ARGV[2]) then return 0 end " +
            "redis.call('HSET', KEYS[1], 'state', 'failed', 'reason', ARGV[3], 'updated_at', now) " +
            "redis.call('HDEL', KEYS[1], 'wait_until', 'wait_reason', 'wait_for', 'retry', 'both_off_since') " +
            "redis.call('ZREM', KEYS[2], ARGV[1]) " +
            "redis.call('EXPIRE', KEYS[1], ARGV[4]) " +
            "finish(KEYS[1], 'failed', ARGV[6], ARGV[7], now) " +
            "redis.call('PUBLISH', ARGV[5], ARGV[1]) " +
            "return 3";

    private final JedisPool pool;

    public TransferStore(String host, int port) {
        this.pool = new JedisPool(new JedisPoolConfig(), host, port);
    }

    private static String key(String id) {
        return "transfer:" + id;
    }

    // D1
    private static String offerKey(String id) {
        return "offer:" + id;
    }

    // D1: today's date in DAY_ZONE, e.g. "2026-10-24".
    public static String today() {
        return LocalDate.now(DAY_ZONE).toString();
    }

    // D1: the current hour in DAY_ZONE, "00".."23".
    public static String hourNow() {
        return String.format("%02d", LocalTime.now(DAY_ZONE).getHour());
    }

    /**
     * D1: remembers name + size from FILE_REQUEST. The record itself is
     * only created when the receiver accepts (start), which may happen on
     * another pod, so this waits in Redis until then (max 1 hour).
     */
    public void offer(String id, String name, long size) {
        try (Jedis jedis = pool.getResource()) {
            String k = offerKey(id);
            jedis.hset(k, Map.of("name", nz(name), "size", String.valueOf(size)));
            jedis.expire(k, OFFER_TTL_SECONDS);
        }
    }

    /** Creates the record when the receiver accepts. Safe to call twice. */
    public boolean start(String id, String from, String to) {
        try (Jedis jedis = pool.getResource()) {
            Object r = jedis.eval(START_SCRIPT,
                    List.of(key(id), ACTIVE_KEY, offerKey(id)),
                    List.of(id, nz(from), nz(to), String.valueOf(RECORD_MAX_TTL_SECONDS), CHANGED_CHANNEL));
            return toLong(r) == 1L;
        }
    }

    /**
     * Applies one event. user = the client that sent it (must be from/to),
     * or "" when the server itself decides (peer left, no response).
     */
    public Result apply(String id, String event, String path, String pct, String reason, String user) {
        return apply(id, event, path, pct, reason, user, 0);
    }

    /** B3b: same, with waitSecs for a 'waiting' event (seconds the receiver will wait). */
    public Result apply(String id, String event, String path, String pct, String reason,
                        String user, long waitSecs) {
        try (Jedis jedis = pool.getResource()) {
            Object r = jedis.eval(APPLY_SCRIPT,
                    List.of(key(id), ACTIVE_KEY),
                    List.of(id, nz(event), nz(path), nz(pct), nz(reason),
                            String.valueOf(FINISHED_TTL_SECONDS), CHANGED_CHANNEL, nz(user),
                            String.valueOf(waitSecs), today(), hourNow()));
            return toResult(r);
        }
    }

    /**
     * B3b: fails a transfer that has been silent for silentMs — unless it is
     * waiting (for its sender, or B3c: for its receiver) and
     * wait_until + waitMarginMs has not passed.
     */
    public Result failIfSilent(String id, long silentMs, long waitMarginMs,
                               String silentReason, String waitedSenderReason,
                               String waitedReceiverReason) {
        try (Jedis jedis = pool.getResource()) {
            Object r = jedis.eval(SILENT_FAIL_SCRIPT,
                    List.of(key(id), ACTIVE_KEY),
                    List.of(id, String.valueOf(silentMs), String.valueOf(waitMarginMs),
                            nz(silentReason), nz(waitedSenderReason),
                            String.valueOf(FINISHED_TTL_SECONDS), CHANGED_CHANNEL,
                            nz(waitedReceiverReason), today(), hourNow()));
            return toResult(r);
        }
    }

    /** F6: start the "both peers offline" timer (true if this call started it). */
    public boolean markBothOffline(String id) {
        try (Jedis jedis = pool.getResource()) {
            return toLong(jedis.eval(MARK_BOTH_OFF_SCRIPT, List.of(key(id)), List.of())) == 1L;
        }
    }

    /** F6: a peer is back, so stop the "both peers offline" timer. */
    public void clearBothOffline(String id) {
        try (Jedis jedis = pool.getResource()) {
            jedis.hdel(key(id), "both_off_since");
        }
    }

    /** F6: fails the transfer if both peers have been offline for graceMs. */
    public Result failIfBothOffline(String id, long graceMs, String reason) {
        try (Jedis jedis = pool.getResource()) {
            Object r = jedis.eval(BOTH_OFF_FAIL_SCRIPT,
                    List.of(key(id), ACTIVE_KEY),
                    List.of(id, String.valueOf(graceMs), nz(reason),
                            String.valueOf(FINISHED_TTL_SECONDS), CHANGED_CHANNEL, today(), hourNow()));
            return toResult(r);
        }
    }

    /** One transfer's record (empty map if it no longer exists). */
    public Map<String, String> get(String id) {
        try (Jedis jedis = pool.getResource()) {
            return jedis.hgetAll(key(id));
        }
    }

    /**
     * B3c: the active transfers (not done / failed) where this user is the
     * sender or the receiver, for MY_TRANSFERS on login. A scan of
     * transfers:active is fine for now (small); later a per-user index.
     */
    public List<Map<String, String>> activeFor(String user) {
        List<Map<String, String>> mine = new ArrayList<>();
        if (user == null || user.isEmpty()) return mine;
        try (Jedis jedis = pool.getResource()) {
            for (String id : jedis.zrange(ACTIVE_KEY, 0, -1)) {
                Map<String, String> t = jedis.hgetAll(key(id));
                if (t == null || t.isEmpty()) continue;
                String state = t.get("state");
                if ("done".equals(state) || "failed".equals(state)) continue;
                if (user.equals(t.get("from")) || user.equals(t.get("to"))) {
                    mine.add(t);
                }
            }
        }
        return mine;
    }

    /** All active transfer ids. */
    public List<String> activeIds() {
        try (Jedis jedis = pool.getResource()) {
            return new ArrayList<>(jedis.zrange(ACTIVE_KEY, 0, -1));
        }
    }

    /** Active ids not updated since (now - silentMs), by Redis time. */
    public List<String> silentIds(long silentMs) {
        try (Jedis jedis = pool.getResource()) {
            Object t = jedis.eval("local t = redis.call('TIME') " +
                    "return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)",
                    List.of(), List.of());
            long cutoff = toLong(t) - silentMs;
            return new ArrayList<>(jedis.zrangeByScore(ACTIVE_KEY, "-inf", String.valueOf(cutoff)));
        }
    }

    public void close() {
        pool.close();
    }

    private static Result toResult(Object r) {
        return switch ((int) toLong(r)) {
            case 1 -> Result.CHANGED;
            case 2 -> Result.DONE;
            case 3 -> Result.FAILED;
            case 4 -> Result.RESUMED;
            case 5 -> Result.PAUSED;
            default -> Result.IGNORED;
        };
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static long toLong(Object o) {
        return (o instanceof Long l) ? l : 0L;
    }
}