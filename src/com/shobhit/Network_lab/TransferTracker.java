package com.shobhit.Network_lab;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Mesh v2 S3: everything the server does with transfer events.
 *
 *  - started:  when the receiver accepts (FILE_ACCEPT)
 *  - events:   TRANSFER_EVENT|id=..|state=..|path=..|pct=..|reason=..|secs=.. from clients
 *  - peer left: a user who disconnects and does not come back within
 *               PEER_LEFT_GRACE_MS:
 *               B3c: transfers where they are the RECEIVER become "waiting
 *               for receiver" until created_at + TTL (the same time a sender
 *               gets); their peer-app keeps the chunks and continues after a
 *               restart once their Java has checked MY_TRANSFERS.
 *               B3b: transfers where they are the SENDER are left alone:
 *               the receiver is the active side and always reports the
 *               outcome itself (done, waiting, expired, never got ready).
 *  - my transfers: B3c, on login the client gets its active transfers
 *               (MY_TRANSFER lines + MY_TRANSFERS_END), so after a restart
 *               it can compare them with what its peer-app restored.
 *  - retrying:  B3b: the receiver reports each of peer-app's quick tries
 *               (retry=n/3); the mesh shows "reconnecting n/3". Also keeps
 *               the record alive for the backup sweeper.
 *  - waiting:   B3b: the receiver reports "waiting" (sender gone, chunks
 *               kept) with the seconds it will wait; the mesh shows it.
 *  - backup:    a transfer silent for NO_RESPONSE_MS -> failed, except a
 *               waiting one (for sender or receiver) before its wait_until
 *               (+ WAIT_MARGIN_MS).
 *  - metrics:   counted only when THIS pod's call made the transfer
 *               done/failed (the Lua script decides), so exactly once
 *               no matter how many pods there are.
 *  - dashboard: D1, one event per change for the dashboard's feed
 *               (only from the pod whose call made the change).
 */
public class TransferTracker {

    // A user disconnecting is often a short network blip: the client
    // reconnects and its peer-app keeps transferring. Wait before deciding.
    private static final long PEER_LEFT_GRACE_MS = 30_000;
    // Backup only: peers normally report every outcome themselves.
    private static final long NO_RESPONSE_MS = 120_000;
    

    // B3d: after a server start, wait before the first sweep. Clients need a
    // moment to reconnect and send what happened while the server was down;
    // without this every transfer would look "silent" and be failed at once.
    private static final long START_GRACE_MS = 3 * 60_000;
    
    private static final long SWEEP_EVERY_MS = 15_000;
    // B3b: a waiting transfer is failed by the backup only this long after
    // its wait_until (normally the receiver reports "expired" itself first).
    private static final long WAIT_MARGIN_MS = 120_000;
    // B3b: used if a client says "waiting" without secs. Same variable and
    // default as peer-app's transfer lifetime.
    // B3c: also how long a receiver who left is waited for (from created_at).
    private static final long TRANSFER_TTL_SECS = envLong("PEER_TRANSFER_TTL_SECS", 1800);
    private static final long MAX_WAIT_SECS = 86_400;

    private static final int MAX_ID_LENGTH = 64;

    // D1: a done transfer this big (bytes) is "important" on the dashboard.
    // F4: 1 GB = 1024^3 bytes, the same as the dashboard page.
    private static final long BIG_BYTES = envLong("DASHBOARD_BIG_BYTES", 1_073_741_824L);

    // F6: both peers offline this long (counted from when the second one was
    // found gone) -> the transfer fails with "both peers left".
    private static final long BOTH_OFFLINE_GRACE_SECS = envLong("BOTH_OFFLINE_GRACE_SECS", 300);

    private final TransferStore store;
    private final RedisClientRegistry registry;
    private final PrometheusMetricsServer prometheus; // may be null
    private final DashboardEvents events;              // D1, may be null
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "transfer-tracker");
                t.setDaemon(true);
                return t;
            });

    public TransferTracker(TransferStore store, RedisClientRegistry registry,
                           PrometheusMetricsServer prometheus) {
        this(store, registry, prometheus, null);
    }

    /** D1: same, plus the dashboard's events feed. */
    public TransferTracker(TransferStore store, RedisClientRegistry registry,
                           PrometheusMetricsServer prometheus, DashboardEvents events) {
        this.store = store;
        this.registry = registry;
        this.prometheus = prometheus;
        this.events = events;
    }

    public void startSweeper() {
        // B3d: first sweep after START_GRACE_MS, then every SWEEP_EVERY_MS.
        scheduler.scheduleAtFixedRate(this::sweepSilent,
                START_GRACE_MS, SWEEP_EVERY_MS, TimeUnit.MILLISECONDS);
        // F6: same timing for the "both peers offline" check.
        scheduler.scheduleAtFixedRate(this::sweepBothOffline,
                START_GRACE_MS, SWEEP_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * D1: the sender asked (FILE_REQUEST). Keeps name + size for the
     * dashboard until the receiver accepts. Size that isn't a number = 0.
     */
    public void offered(String id, String name, String size) {
        if (!validId(id)) return;
        long bytes;
        try {
            bytes = Math.max(0, Long.parseLong(size == null ? "0" : size.trim()));
        } catch (NumberFormatException e) {
            bytes = 0;
        }
        String n = name == null ? "" : name;
        if (n.length() > 200) n = n.substring(0, 200);
        try {
            store.offer(id, n, bytes);
        } catch (Exception e) {
            System.out.println("[TRANSFER] offer failed id=" + id + ": " + e.getMessage());
        }
    }

    /** The receiver accepted: from = sender, to = receiver. */
    public void started(String id, String from, String to) {
        if (!validId(id)) return;
        try {
            if (store.start(id, from, to)) {
                dash(DashboardEvents.ROUTINE, "started", id, "started");
            }
        } catch (Exception e) {
            System.out.println("[TRANSFER] start failed id=" + id + ": " + e.getMessage());
        }
    }

    /**
     * One TRANSFER_EVENT line from a client.
     * Format: TRANSFER_EVENT|id=<id>|state=<path|progress|retrying|waiting|done|failed>|path=..|pct=..|reason=..|secs=..|retry=..
     * Fields are key=value, in any order; unknown fields are ignored.
     * secs:  B3b, only for waiting — how long the receiver will keep waiting.
     * retry: B3b, only for retrying — which quick try, e.g. "2/3".
     */
    public void onClientEvent(String user, String line) {
        Map<String, String> f = parseFields(line);
        String id = f.get("id");
        String state = f.get("state");
        if (!validId(id) || state == null) return;
        long secs = 0;
        String reason = f.get("reason");
        if (state.equals("waiting")) {
            secs = parseSecs(f.get("secs"));
            if (secs <= 0) secs = TRANSFER_TTL_SECS;
        } else if (state.equals("retrying")) {
            reason = f.get("retry"); // stored as the "retry" field, e.g. "2/3"
        }
        apply(id, state, f.get("path"), f.get("pct"), reason, user, secs);
    }

    /** A user's session ended (they were the owner, i.e. really left). */
    public void userLeft(String user) {
        scheduler.schedule(() -> {
            try {
                if (registry.getInstanceId(user) != null) {
                    return; // back online — transfers may still be fine
                }
                for (String id : store.activeIds()) {
                    Map<String, String> t = store.get(id);
                    if (user.equals(t.get("to"))) {
                        // B3c: the receiver is gone, but its peer-app keeps
                        // the chunks. Wait for it like for a sender, until
                        // created_at + TTL; the sweeper fails it after that.
                        apply(id, "receiver_left", null, null, "receiver offline (" + user + ")", "",
                                TRANSFER_TTL_SECS);
                    } else if (user.equals(t.get("from"))) {
                        // B3b: the sender is gone. The receiver waits for it
                        // and reports the outcome itself — don't fail here.
                        System.out.println("[TRANSFER] sender " + user + " left, receiver decides id=" + id
                                + " state=" + t.get("state"));
                    }
                    // F6: if the OTHER side is offline too, start the both-offline timer.
                    String other = user.equals(t.get("to")) ? t.get("from")
                            : user.equals(t.get("from")) ? t.get("to") : null;
                    if (other != null && registry.getInstanceId(other) == null && store.markBothOffline(id)) {
                        System.out.println("[TRANSFER] both peers offline id=" + id + ", fails in "
                                + BOTH_OFFLINE_GRACE_SECS + "s unless one comes back");
                        dash(DashboardEvents.IMPORTANT, "waiting", id,
                                "both peers offline, cancels in " + Math.max(1, BOTH_OFFLINE_GRACE_SECS / 60) + " min");
                    }
                }
            } catch (Exception e) {
                System.out.println("[TRANSFER] peer-left check failed for " + user + ": " + e.getMessage());
            }
        }, PEER_LEFT_GRACE_MS, TimeUnit.MILLISECONDS);
    }

    // Runs on every pod; the Lua script makes sure only one pod's call
    // actually marks a transfer failed (and counts it).
    private void sweepSilent() {
        try {
            for (String id : store.silentIds(NO_RESPONSE_MS)) {
                TransferStore.Result r = store.failIfSilent(id, NO_RESPONSE_MS, WAIT_MARGIN_MS,
                        "no response", "sender did not come back", "receiver did not come back");
                if (r == TransferStore.Result.FAILED) {
                    if (prometheus != null) prometheus.recordTransferFailed();
                    System.out.println("[TRANSFER] failed id=" + id + " (sweeper)");
                    dashFailed(id);
                }
            }
        } catch (Exception e) {
            System.out.println("[TRANSFER] sweep failed: " + e.getMessage());
        }
    }

    // F6: fails transfers whose sender AND receiver have both been offline for
    // BOTH_OFFLINE_GRACE_SECS. If either one is back, the timer is cleared.
    // Runs on every pod; the Lua script makes sure only one pod fails it.
    private void sweepBothOffline() {
        try {
            for (String id : store.activeIds()) {
                Map<String, String> t = store.get(id);
                if (nz(t.get("both_off_since")).isEmpty()) continue;
                if (registry.getInstanceId(nz(t.get("from"))) != null
                        || registry.getInstanceId(nz(t.get("to"))) != null) {
                    store.clearBothOffline(id); // someone is back: cancel the timer
                    continue;
                }
                TransferStore.Result r = store.failIfBothOffline(id, BOTH_OFFLINE_GRACE_SECS * 1000, "both peers left");
                if (r == TransferStore.Result.FAILED) {
                    if (prometheus != null) prometheus.recordTransferFailed();
                    System.out.println("[TRANSFER] failed id=" + id + " (both peers left)");
                    dashFailed(id);
                }
            }
        } catch (Exception e) {
            System.out.println("[TRANSFER] both-offline sweep failed: " + e.getMessage());
        }
    }

    private void apply(String id, String state, String path, String pct, String reason,
                       String user, long waitSecs) {
        try {
            TransferStore.Result r = store.apply(id, state, path, pct, reason, user, waitSecs);
            if (r == TransferStore.Result.DONE) {
                if (prometheus != null) prometheus.recordTransferPath(path);
                System.out.println("[TRANSFER] done id=" + id + " path=" + path);
                dashDone(id);
            } else if (r == TransferStore.Result.FAILED) {
                if (prometheus != null) prometheus.recordTransferFailed();
                System.out.println("[TRANSFER] failed id=" + id + " reason=" + reason);
                dashFailed(id);
            } else if (r == TransferStore.Result.PAUSED) {
                // F2: only the first "waiting" of a pause; the receiver repeats
                // it every minute (with fewer secs) and those return CHANGED.
                System.out.println("[TRANSFER] waiting id=" + id + " for " + waitSecs + "s"
                        + (reason == null || reason.isEmpty() ? "" : " (" + reason + ")"));
                dash(DashboardEvents.IMPORTANT, "waiting", id,
                        "waiting for sender (" + Math.max(1, waitSecs / 60) + " min)");
            } else if (r == TransferStore.Result.CHANGED && state.equals("receiver_left")) {
                System.out.println("[TRANSFER] waiting for receiver id=" + id
                        + " (until created + " + waitSecs + "s) " + reason);
                dash(DashboardEvents.IMPORTANT, "waiting", id, "receiver left, waiting for receiver");
            } else if (r == TransferStore.Result.CHANGED && state.equals("retrying")) {
                dash(DashboardEvents.ROUTINE, "retrying", id, "retrying " + nz(reason));
            } else if (r == TransferStore.Result.RESUMED) {
                // F3: "resumed at 0%" looks odd, so only show the % when it is above 0.
                String nowPct = nz(store.get(id).get("pct")).trim();
                double p;
                try {
                    p = nowPct.isEmpty() ? 0 : Double.parseDouble(nowPct);
                } catch (NumberFormatException e) {
                    p = 0;
                }
                dash(DashboardEvents.IMPORTANT, "resumed", id,
                        p > 0 ? "resumed at " + nowPct + "%" : "resumed");
            }
        } catch (Exception e) {
            System.out.println("[TRANSFER] apply failed id=" + id + " state=" + state + ": " + e.getMessage());
        }
    }

    // ---------------- D1: dashboard events ----------------

    /** One transfer event; the record gives the names (it is kept 30 s after done/failed). */
    private void dash(String level, String state, String id, String what) {
        if (events == null) return;
        try {
            Map<String, String> t = store.get(id);
            String from = nz(t.get("from"));
            String to = nz(t.get("to"));
            events.transfer(level, state, id, from, to,
                    from + " → " + to + " " + shortId(id) + " " + what);
        } catch (Exception e) {
            System.out.println("[DASHBOARD] transfer event failed id=" + id + ": " + e.getMessage());
        }
    }

    /** Done: important if big (>= BIG_BYTES) or it survived a pause. */
    private void dashDone(String id) {
        if (events == null) return;
        try {
            Map<String, String> t = store.get(id);
            long size = num(t.get("size"));
            long pauses = num(t.get("pauses"));
            long ms = num(t.get("updated_at")) - num(t.get("created_at"));
            List<String> parts = new ArrayList<>();
            if (size > 0) parts.add(bytes(size));
            if (!nz(t.get("path")).isEmpty()) parts.add(t.get("path"));
            if (ms > 0) parts.add(duration(ms));
            if (pauses > 0) parts.add("paused " + pauses + "×");
            String level = (size >= BIG_BYTES || pauses > 0)
                    ? DashboardEvents.IMPORTANT : DashboardEvents.ROUTINE;
            dash(level, "done", id, "done" + (parts.isEmpty() ? "" : " (" + String.join(", ", parts) + ")"));
        } catch (Exception e) {
            System.out.println("[DASHBOARD] done event failed id=" + id + ": " + e.getMessage());
        }
    }

    /** Failed: always important; the reason comes from the record. */
    private void dashFailed(String id) {
        if (events == null) return;
        try {
            String why = nz(store.get(id).get("reason"));
            dash(DashboardEvents.IMPORTANT, "failed", id, "failed" + (why.isEmpty() ? "" : ": " + why));
        } catch (Exception e) {
            System.out.println("[DASHBOARD] failed event failed id=" + id + ": " + e.getMessage());
        }
    }

    // First 6 characters, like the dashboard shows it.
    private static String shortId(String id) {
        return id.length() > 6 ? id.substring(0, 6) : id;
    }

    private static long num(String s) {
        try {
            return s == null || s.isEmpty() ? 0 : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // F4: 1 KB = 1024 bytes, 1 MB = 1024 KB, 1 GB = 1024 MB (same as the dashboard).
    private static final long KB = 1024L, MB = 1024L * KB, GB = 1024L * MB;

    // 1610612736 -> "1.5 GB", 31457280 -> "30 MB", 5120 -> "5 KB"
    private static String bytes(long b) {
        if (b >= GB) return String.format("%.1f GB", (double) b / GB);
        if (b >= MB) return Math.round((double) b / MB) + " MB";
        if (b >= KB) return Math.round((double) b / KB) + " KB";
        return b + " B";
    }

    // 16000 -> "16 s", 125000 -> "2 min 5 s"
    private static String duration(long ms) {
        long s = Math.max(1, ms / 1000);
        if (s < 60) return s + " s";
        return (s / 60) + " min " + (s % 60) + " s";
    }

    /**
     * B3c: the lines a client gets on login: one MY_TRANSFER line per active
     * transfer where it is sender or receiver, then MY_TRANSFERS_END with the
     * count (sent even when it is 0, so the client knows the list is
     * complete). On a Redis error: no lines at all; the client keeps what it
     * has and the TTL is the safety net.
     *
     *   MY_TRANSFER|<id>|<state>|<from>|<to>|<pct>
     *   MY_TRANSFERS_END|<count>
     */
    public List<String> myTransferLines(String user) {
        List<String> lines = new ArrayList<>();
        try {
            for (Map<String, String> t : store.activeFor(user)) {
                // F6: this user is back, so a "both offline" timer no longer applies.
                if (!nz(t.get("both_off_since")).isEmpty()) store.clearBothOffline(nz(t.get("id")));
                lines.add(myTransferLine(t));
            }
        } catch (Exception e) {
            System.out.println("[TRANSFER] my transfers failed for " + user + ": " + e.getMessage());
            return List.of();
        }
        lines.add("MY_TRANSFERS_END|" + lines.size());
        return lines;
    }

    static String myTransferLine(Map<String, String> t) {
        return "MY_TRANSFER|" + nz(t.get("id")) + "|" + nz(t.get("state")) + "|" + nz(t.get("from"))
                + "|" + nz(t.get("to")) + "|" + (t.get("pct") == null || t.get("pct").isEmpty() ? "0" : t.get("pct"));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // "TRANSFER_EVENT|id=t1|state=path|path=relay" -> {id=t1, state=path, path=relay}
    static Map<String, String> parseFields(String line) {
        Map<String, String> fields = new HashMap<>();
        String[] parts = line.split("\\|");
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq > 0) {
                fields.put(parts[i].substring(0, eq).trim(), parts[i].substring(eq + 1).trim());
            }
        }
        return fields;
    }

    static boolean validId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_LENGTH) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) return false;
        }
        return true;
    }

    // B3b: secs from a client — a number, 0..MAX_WAIT_SECS, else 0.
    static long parseSecs(String s) {
        if (s == null) return 0;
        try {
            long v = Long.parseLong(s.trim());
            return (v < 0) ? 0 : Math.min(v, MAX_WAIT_SECS);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long envLong(String name, long fallback) {
        try {
            long v = Long.parseLong(System.getenv().getOrDefault(name, String.valueOf(fallback)).trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public void stop() {
        scheduler.shutdownNow();
        store.close();
    }

    // For S4 (mesh): read access to the shared state.
    public TransferStore store() {
        return store;
    }
}