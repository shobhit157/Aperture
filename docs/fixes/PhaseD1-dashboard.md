# Phase D1: Live dashboard (page + WebSocket)

> [!NOTE]
> **Status:** ✅ done and tested on EC2 (2 server pods, image `shobhit3718/signaling-server:d1`), 7 Dec 2026.
> Merged in PR #7 · problems found on the way: [Phase_D1_Dashboard_Problems_30nov2026.md](../problems/Phase_D1_Dashboard_Problems_30nov2026.md)

D1 is the first part of the control plane: **one page** (`dashboard.html`) that shows, live,
who is online, which transfers are moving or waiting, what happened recently, and simple
history counts. It only **reads**. Controls (log bots out, scale, test transfers) come in D3.

---

## 1. How it fits together

```mermaid
flowchart LR
  C[Clients<br/>admin, bots] -- TRANSFER_EVENT / join / leave / chat --> S[Signaling server pods<br/>Java]
  S -- Lua scripts --> R[(Redis)]
  R -- mesh:changed + dashboard:feed<br/>pub/sub --> S
  S -- WebSocket :5001<br/>NodePort 30001 --> P[dashboard.html<br/>browser]
```

- Every change is written to **Redis** by **one Lua script**, so it happens once even with several pods.
- Each pod listens to Redis pub/sub and pushes updates to the browsers connected to it.
- The page never writes anything. It only listens.

## 2. Server parts

| Part | File | What it does |
|---|---|---|
| History counters | `TransferStore.java` (`FINISH_FN` inside the Lua scripts) | When a transfer becomes done/failed: all-time, per-day and per-hour counters, failure kind, resumed count, last-100 history |
| Event feed | `DashboardEvents.java` | Stores events in `dashboard:events:all` / `:important` (100 each) and publishes them on `dashboard:feed`. Chat is published only (live, not stored) |
| Event wiring | `TransferTracker.java` | One dashboard event per real change, only from the pod whose call made it |
| Peers + stats | `DashboardData.java` | Pipelined Redis reads → `peers` JSON (list capped at 100) and `stats` JSON (direct rate over the last 100) |
| WebSocket | `MeshEventServer.java` | `hello` on connect, `event` when something happens, and `peers` / `stats` / `finished` every 2 s |

## 3. WebSocket messages (server → page)

| Type | When | Contains |
|---|---|---|
| `hello` | once, on connect | `features`, `peers`, `stats`, `finished`, `events.important`, `events.all` |
| `snapshot` / `update` | on transfer changes | live transfers (state, path, pct, wait_for, wait_left_ms, retry…) |
| `event` | as it happens | one event: join, leave, chat, or transfer (`level` important/routine) |
| `peers` | every 2 s | `total`, `admins`, `bots`, `users`, `offline_waited`, `list[{name, kind, state, pod, waiting}]`, `more` |
| `stats` | every 2 s | `online`, `active`, `today`, `all_time`, `direct`, `hours`, `pods` (D2) |
| `finished` | every 2 s | the last 20 finished transfers from history |

Unknown types are ignored by the page, so the server can add new ones safely.

## 4. Redis keys used by D1

| Key | What | Kept |
|---|---|---|
| `stats:done`, `stats:failed`, `stats:done:<path>`, `stats:done:resumed`, `stats:failed:<kind>` | all-time counters | no expiry* |
| `stats:day:<date>:…` | per-day counters (time zone `DASHBOARD_TZ`, default Asia/Kolkata) | 8 days |
| `stats:hour:<date>:<HH>:done\|failed` | "Today by hour" | 8 days |
| `transfers:history` | last 100 finished transfers (JSON) | last 100 |
| `dashboard:events:all` / `:important` | recent events | last 100 each |
| `offer:<id>` | file name + size from `FILE_REQUEST` until accepted | 1 h |
| `transfer:<id>` | the live record (+ `both_off_since` for F6) | until done/failed + 30 s |

> [!WARNING]
> \* Redis on k3s has **no persistence yet**: stopping EC2 wipes all of the above. Planned with D2.

## 5. The page

Always dark, vanilla JS, no libraries. Panels:

- **KPI tiles:** users online, active transfers, direct rate (last 100), resumed today, failed today (expired / peer left / other), signaling pods (D2)
- **Peers:** online / waiting / offline · others waiting, with the pod in the tooltip
- **Live mesh:** online peers only; lines only for live transfers (moving, retrying, done/failed fading for 10 s); labels drawn on top
- **Transfers:** Needs attention (retrying + failures from the last 15 min) · Waiting for a peer · Notable finished (≥ 1 GB or resumed)
- **Chat:** joins/leaves (also after a reload) + live chat
- **Recent events:** Important / All
- **Today by hour:** done vs failed bars

Open it at `http://<EC2-IP>:8080/dashboard.html` (served from `~/mesh-web`). Another WebSocket port can be passed with `?ws=<port>`.

## 6. Fixes after the first EC2 test (F1–F6)

| Fix | Problem | Change | Files |
|---|---|---|---|
| **F1** | Mesh showed waiting lines and offline peers; labels hidden behind the server | Mesh: online peers + live transfers only; draw order server → lines → peers → labels. New **"Waiting for a peer"** section (who is offline + minutes left, or "both offline · cancels within 5 min"). Needs attention = retrying + failures from the last 15 min. Legend updated | `dashboard.html` |
| **F2** | "waiting for sender" repeated every minute | APPLY script returns **5 = PAUSED** only for the first `waiting` of a pause; the tracker sends the event only then | `TransferStore.java`, `TransferTracker.java` |
| **F3** | "resumed at 0%" | the % is shown only when above 0 | `TransferTracker.java` |
| **F4** | 30 MiB file shown as 31 MB | 1 MB = 1,048,576 bytes; "big" = 1 GiB, on server and page | `TransferTracker.java`, `dashboard.html` |
| **F5** | admin sometimes shown offline (Issue 2) | no code: covered by F1, checked in the tests | — |
| **F6** | a transfer with **both** peers gone stayed "waiting" for 30 min | when the second peer is found gone, `both_off_since` is set (once, `HSETNX`); the sweeper fails it after `BOTH_OFFLINE_GRACE_SECS` (default 300) with **"both peers left"** (counted as `peer_left`); the timer is cleared if either peer comes back or logs in | `TransferStore.java`, `TransferTracker.java` |

Only-sender or only-receiver offline is unchanged: the 30 min transfer lifetime still applies.

## 7. EC2 tests (7 Dec 2026)

Setup: k3s on EC2, 2 signaling pods, admin and admin2 on the laptop (each in its own folder, on **different pods**), `BOTH_OFFLINE_GRACE_SECS=60` for testing.

| # | Test | Result |
|---|---|---|
| 1 | Clean transfer, 30 MB | ✅ "done (30 MB, direct, 1 s)" (F4) |
| 2 | Kill the sender mid-transfer, 1.5 GB | ✅ waiting section "admin offline · 29 min left", no mesh line, admin off the mesh (F1); **one** "waiting for sender" event (F2); "resumed at 33%" (F3); "done (1.5 GB, direct, 9 min 31 s, paused 1×)" |
| 3 | Both peers offline | ✅ "both peers offline, cancels in 1 min" → **"failed: both peers left"** after 60 s + sweep; Failed today 1 · 1 peer left (F6) |
| 3b | Both offline, peers back after the fail | ✅ both clients: `[restart] … removed: no longer active on the server` |
| 3c | Both offline, one back within the grace | ✅ timer cleared, transfer resumed and finished (paused 2×) |
| 4 | Reload the page mid-transfer | ✅ KPIs, events (no duplicates), mesh come back |
| 5 | Two pods | ✅ admin on pod `…f5`, admin2 on `…a0` |
| 6 | `mesh.html` | ✅ still works |
| F5 | admin stays on the mesh while online | ✅ |

## 8. Settings

| Variable | Default | Used for |
|---|---|---|
| `DASHBOARD_TZ` | `Asia/Kolkata` | which day "today" is |
| `DASHBOARD_BIG_BYTES` | `1073741824` (1 GiB) | "big" done transfer = important event |
| `BOTH_OFFLINE_GRACE_SECS` | `300` | F6 grace before "both peers left" |

## 9. Open notes (for B4 / D2)

- [ ] Redis persistence (volume + `appendonly yes`): data is lost when EC2 stops
- [ ] Clients see their **own** "joined the chat" line
- [ ] "resumed" is shown when only the receiver comes back while the sender is still offline
- [ ] A short "retrying 1/3" right after "fetching", before a path is found
- [ ] Many live transfers + history at scale → [Dashboard-scale-and-history.md](../future-plans/Dashboard-scale-and-history.md)
- [ ] From the problems doc: `/cancel`, send-to-self check, show `PEER_REJECTED`, pass the full sender address (no Iroh DNS dependency)
