# Dashboard at scale: live transfers, history and data

> [!NOTE]
> **Status:** 💡 planned (ideas from the D1 tests, 7 Dec 2026). Not built yet.
> D1 is fine for a few users. These ideas are for B4 (20 bots), D2/D4 and Phase U.
> Related: [PhaseD1-dashboard.md](../fixes/PhaseD1-dashboard.md) · [roadmap](../roadmap.md)

---

## 1. Many live transfers at the same time

**Today (D1):** one curved line per transfer; several between the same two peers fan out.
Fine for a handful. With 20 bots and `!send all all`, the mesh turns into a tangle of lines and labels.

| Option | How it looks | Good for |
|---|---|---|
| A. One line per transfer (now) | every transfer is its own curve | ≤ ~10 live transfers |
| B. Group by pair | one line per pair with a badge like **"3 · avg 45%"**, thicker when busy; hover shows the list | many transfers between the same peers |
| C. Mesh + live list | a **"Live transfers"** table under the mesh: one row per transfer (id, from → to, progress bar, direct/relay) | dozens of transfers; nothing gets lost |
| **D. Auto-switch** ✅ | up to ~12 lines → A; above that → B on the mesh + the full list C | best of both |

**Chosen: D.** Mesh v2's rule says the dashboard must show **every transfer, live, at any scale**.
The live list guarantees that; grouping keeps the mesh readable.

**When:** B4 (when there are 20 bots to test with) or D4.

---

## 2. History at scale

D1 keeps the **last 100** finished transfers. With 20 bots, 100 can come and go in minutes.

- **History table** (own tab): time · from → to · file · size · direct/relay · duration · speed (MB/s) · pauses · result.
  Filters: done / failed, user, path, big, resumed; search by id or user; pages of 50.
- **Summaries:** per pair / per user (e.g. "bot-3 → bot-7: 42 done · 3 failed · avg 35 MB/s"),
  failure reasons (expired / peer left / both peers left / other), direct vs relay over time.
- **Concurrency chart:** the 2 s tick already knows how many transfers are active. Save the **peak per minute**
  and chart it ("peak 18 at 14:05"). This is the real "many at the same time" view.
- **Swimlane timeline:** one row per user, each transfer a bar from start to end, so overlaps are easy to see.

**When:** D2 / D4 (table + filters + concurrency chart first).

---

## 3. Per-transfer stage bar (with timestamps)

Each finished transfer gets a **bar** split into coloured stages. **Click** it to see every step with its time.

```
c6e81f  admin → admin2  test300mb.bin  300 MB  [██relay██|████direct████|░paused░|███direct███]  done ✓
        ▼ click
        05:40:01  started
        05:40:03  connected · relay
        05:40:09  switched to direct
        05:40:21  paused · sender offline (at 42%)
        05:42:10  resumed at 42%
        05:42:30  done · 300 MB · 2 min 29 s · paused 1×
```

Colours: relay = orange, direct = blue, paused = purple, failed = red. Segment width = how long the stage lasted.

**How:**
1. The APPLY script (it already sees every stage change) adds one small entry to `transfer:<id>:steps`
   on each **real** change: started, path, retrying, waiting, resumed, both offline, done/failed.
   Progress ticks are **not** saved, so it's ~5–15 entries per transfer.
2. When the transfer finishes, its steps are copied into its `transfers:history` entry.
3. The History table draws the bar from the steps; click shows the list.

Also useful for debugging: where did a transfer pause, and why was it slow?

**When:** with the History table (D2 / D4).

---

## 4. Storage: keep detail briefly, summaries for long

**Problem:** with 1,000 users × 20 transfers a day = 20,000 rows/day (~6 MB/day, ~2 GB/year),
growing with users. Most rows are boring ("done, direct, 4 s") and never looked at again.

| Tier | What | Size | Kept |
|---|---|---|---|
| 1. Live | the transfer record (have it) | tiny | while active + 30 s |
| 2. Recent detail | full rows **with the stage bar**, in a **ring buffer** (newest pushes out oldest) | fixed (e.g. last 1,000 or 48 h) | short |
| 3. Summaries | counts and statistics only | **does not grow with users** | months / years |

**Tier 3 tools (fixed size):**
- **Counters per hour / day / month** (have them: `stats:day:*`, `stats:hour:*`), with **roll-up**: old hours → days → months.
- **Histograms** for speed, duration and size: count per bucket (e.g. 0–1 s, 1–4 s, 4–16 s…).
  ~30 numbers/day give average, median and p95, for 10 or 10 million transfers.
- **HyperLogLog** for "how many different users today?": built into Redis (`PFADD` / `PFCOUNT`), ~12 KB/day, ~1% error.
- **Top-K / Count-Min Sketch** for "which pairs fail most?": fixed memory, approximate (Redis Stack).

**Keep the interesting ones:** failures, resumed, big and slow transfers stay in full detail longer (e.g. 30 days).
Normal successful ones only go into the summaries (+ maybe a 1% random sample as examples).

**Result:** from "~2 GB/year and growing with users" to "a few MB, almost fixed".

> [!IMPORTANT]
> First: **Redis persistence** (volume + `appendonly yes`), or none of this survives an EC2 stop. Planned with D2.

---

## 5. Data ownership and consent (Phase U)

**Idea:** the project keeps only **its own** data (summaries), and each user keeps **their own** data on their device.
For deeper insight, the project can **ask** users, and they share only if they say yes.

| Data | Lives on | Why |
|---|---|---|
| Project data: counters, health, failure rates, histograms (no names) | server | needed to run and improve Aperture |
| User data: their transfer history, file names, contacts, chat | **user's device only** | it's theirs |
| Extra insight (e.g. "why are transfers slow on mobile?") | asked from users | **only with consent** |

**How a request works:**
1. Server sends a **signed** `DATA_REQUEST` with purpose, scope and expiry
   (e.g. "your transfer speed summary for the last 7 days, no file names").
2. The app asks the user: **Allow / Deny / Always deny this kind**.
3. The device **summarizes locally** and sends only the summary, never raw rows.
4. The server merges it into the overall result and **deletes** the single reply.
5. Results are shown only if enough users answered (e.g. ≥ 20), so nobody can be singled out (**k-anonymity**).
6. The user can see and revoke what they shared.

**Stronger, later:** federated analytics (compute on devices, combine results), differential privacy
(a little noise per answer; averages stay accurate), secure aggregation (the server sees only the sum).

**Watch out:** consent bias (only "yes" users are counted), fake requests (sign them), and keep the
server's own metadata minimal. India's DPDP Act 2023 is consent-based, so this design fits; check the
details before Aperture has real users.

---

## 6. Order

| When | What |
|---|---|
| D2 | Redis persistence · concurrency chart · raise history cap to 1,000 |
| B4 / D4 | auto-switch mesh (group by pair) + live transfers list |
| D2 / D4 | history table + filters · per-transfer stage bar |
| Later | roll-ups, histograms, HyperLogLog, top-K · keep failures longer |
| Phase U | local history on the device · consent-based data requests |
