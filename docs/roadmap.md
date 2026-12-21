# Aperture Roadmap

> One place for all phases, in order. Details live in the linked docs.
> Update the status here whenever a step finishes.

**Legend:** ✅ done · 🔄 in progress · ⏳ next · 💡 planned · 💤 parked

## Overview

```mermaid
flowchart LR
  R[Chat reconnect ✅] --> A[Phase A<br/>honest transfers ✅] --> M[Mesh v2 ✅] --> B0[B0 identity ✅] --> B2[B2 blobs ✅] --> B3[B3 Java on blobs ✅] --> D1[D1 dashboard ✅] --> B4[B4a–c bots<br/>act like users 🔄] --> D23[D2–D3 health-first<br/>+ controls] --> B5[B5 remove META3] --> D4[D4 polish] --> CI[CI/CD 💡] --> U[Phase U<br/>user app + my mesh 💡] --> S[Phase S<br/>security 💡]
  E[⚡ Early: SSH tunnel<br/>+ close admin ports] -.-> B4
  L[⚡ D3 needs login<br/>or tunnel-only] -.-> D23

  style D1 fill:#27ae60,color:#fff
  style B4 fill:#8e44ad,color:#fff
  style S fill:#c0392b,color:#fff
  style E fill:#e67e22,color:#fff
  style L fill:#e67e22,color:#fff
```

| # | Phase | Goal | Status | Details |
|---|---|---|---|---|
| 1 | Chat reconnect | Sessions survive drops; newest login wins; no zombies | ✅ | `docs/fixes/chat-reconnect/` |
| 2 | Phase A | File transfer is correct and honest about failures | ✅ PR #2 | `docs/future-plans/File-transfer-improvement-plan.md` |
| 3 | Mesh v2 | Transfer state in Redis, one event type per transfer ID, send/receive limits per client | ✅ PR #2 (scale tests in B4c) | `docs/fixes/mesh-v2.md` |
| 4 | **Phase B** | iroh-blobs: verified chunks, resume, receiver fetches | 🔄 B0–B3 done (PR #5, PR #6) · D1 done (PR #7) · **B4a in progress** (6 of 9 tests pass), then B4b, B4c, B4d, B5 | `File-transfer-improvement-plan.md` → Phase B · `docs/fixes/PhaseB4-bots.md` |
| 5 | Dashboard | Health-first control plane: key numbers, what changed, needs attention, transfer cards, safe controls, chat | 🔄 D1 ✅ (PR #7) · D2–D4 later | `docs/Dashboard and User App Design/control-plane-and-user-app.md` · [decision 007](decisions/007-mesh-for-users-health-for-admin.md) |
| 6 | CI/CD | Build + test on every push | 💡 | `docs/future-plans/CI-CD_plan.md` |
| 7 | Phase U | User app: local peer-app + browser screen, **my mesh**, direct transfers with proof | 💡 designed | `docs/Dashboard and User App Design/control-plane-and-user-app.md` · [decision 007](decisions/007-mesh-for-users-health-for-admin.md) |
| 8 | Phase S | Security for both sides: admin (tunnel, admin keys, RBAC) and users (name = key, PIN, device keys, revoke) | 💡 planned (2 early items) | `docs/future-plans/security-plan.md` |

**Order:** dashboard steps are built as soon as their data exists:
D1 ✅ → **B4a → B4b → B4c** → D2–D3 → B4d → B5 → D4 → CI/CD → Phase U → Phase S (security).
Two security items can't wait: the SSH tunnel for admin pages (next EC2 session) and a login before D3 controls exist.

**Focus rule:** until CI/CD is done, only Phase B, Dashboard and CI/CD (plus the two early security items). Everything else is parked (see the end of this file).

---

## 1. Chat reconnect ✅

- [x] Steps 1–5: session IDs, PING/PONG, timeouts, supersede (same pod + cross pod), Redis presence with TTL
- [x] Process ownership: SUPERSEDED → client exits, peer-app stopped

## 2. Phase A: honest file transfer ✅

Evidence: `docs/problems/evidence/` · Bugs: `docs/problems/File-transfer-bugs.md` · Protocol: `docs/peer-app-protocol.md`

- [x] **A1** one result per transfer; receiver replies OK/FAIL; sender errors visible (bugs 1–4)
- [x] **A2** safe saving: per-transfer files, sync before rename, clean names, header limit (5, 6, 8, 12)
- [x] **A3** BLAKE3 hash check (7)
- [x] **A4** progress throttled (11), stop if file changes, timing + addresses; bug 10 not a bug
- [x] Deployed (server + bots); admin ↔ bot (relay) and admin ↔ admin2 (direct) tested, hashes match
- [x] Live path on the mesh (done as part of Mesh v2)
- [x] Merged `file-transfer-phase-a` → `main` (PR #2)

## 3. Mesh v2: transfer state in Redis ✅

Details: `docs/fixes/mesh-v2.md`

- [x] One `TRANSFER_EVENT|id=…|state=…|path=…|pct=…|reason=…` message, always with the transfer ID
- [x] Per-transfer state in Redis (atomic Lua), `mesh:changed` pub/sub between pods
- [x] Updates to the browser batched every 250 ms; full re-read every 10 s; finished lines fade after ~10 s
- [x] Grafana counts each transfer once (only when it becomes final)
- [x] Client limits: at most 1 sending + 1 receiving; extras wait in a queue (B3a: now `MAX_SENDS` / `MAX_RECEIVES`, default 2 + 2)
- [x] S6: old v1 mesh path removed
- [ ] Pending tests → done in **B4c**: two files to the same peer, admin → bot, delete bot mid-transfer, 3 server pods, `!send all all` with 5 bots, delete a server pod

## 4. Phase B: iroh-blobs 🔄

Details: `docs/future-plans/File-transfer-improvement-plan.md` → Phase B · Commands and events: `docs/peer-app-protocol.md` → Part 4

- [x] **B1** spike: share, fetch, resume, path, allow-list, speed → `docs/Experiments/iroh-blobs-phase-b1-spike.md`
- [x] **B0** persistent identity (key file in a data folder, or seed-derived key for bots) + one Iroh `Router` serving META3 (PR #3)
- [x] **B2a** `share` / `allow` / `fetch` on iroh-blobs beside META3; allow-list per peer + hash (PR #4)
- [x] **B2b-1** survive restarts: offers/fetches saved (`offers.json`, `fetches.json`), resume after restart or `kill -9`, clean shutdown on Ctrl+C / SIGTERM (exit fix for the stdin thread) (PR #4)
- [x] **B2b-2** wait smartly: 3 quick tries (5/10/20 s) → `FETCH_WAITING`; `retry <id>` / `retry all`; `cancel <id>`; shares and fetches expire after `PEER_TRANSFER_TTL_SECS` (default 30 min) (PR #4)
- [x] Tests: `tools/blobs-test.sh` — basic, receiver INT/KILL, sender, changed, wait, expire, cancel → **8/8 pass** (use `SIZE_MB=300` while the laptop disk is nearly full)
- [x] B2 binary (`8b386b…`) deployed to admin (`~/peer-app`) and bots (`shobhit3718/dummy-client:b2`); bots now reach the server by Service name (`signaling-server:5000`)
- [x] **B3a** Java on blobs: sender `share` → `FILE_REQUEST` with hash (server adds sender endpoint) → `FILE_ACCEPT` → `PEER_INFO` → `allow` → `FILE_READY` → receiver `fetch`; `TRANSFER_PROTOCOL=blobs|meta3`; `MAX_SENDS` / `MAX_RECEIVES` (default 2 + 2); sender's slot freed after `FILE_READY` (PR #5)
- [x] **B3b** sender drops mid-transfer → receiver reports `retrying` (mesh "reconnecting n/3") → `waiting` (mesh "waiting · N min left", slot freed, chunks kept) → sender back (JOIN / ONLINE list) → `retry` → resumes from the same %; never back → expires after the TTL, line vanishes. Same-file fix: receiver sends `TRANSFER_END … done`, sender unshares (no more stuck `serving`). Server: sender leaving no longer fails the transfer; sweeper skips `waiting` until its deadline (PR #5)
- [x] B3 tests (admin ↔ admin2, images `:b3b`): basic, same file twice, sender drop + resume (71%, 58%), expiry (TTL 120 s), resume **across two server pods** → all pass
- [x] **B3c** restart sync: peer-app reports what it restored (`RESTORED_OFFER` / `RESTORED_FETCH` / `RESTORED`) and waits for Java; server sends `MY_TRANSFER` … `MY_TRANSFERS_END` on login; client compares both lists once → resume / delete (`cancel`, `unshare`) / report failed (`TRANSFER_END failed`); only transfers Java doesn't know are compared (E1); a receiver who leaves is waited for until `created_at` + TTL; mesh "waiting for sender / receiver" (PR #6). [Findings](problems/Before-PhaseB3c-restart-sync-findings.md) · [Plan + results](fixes/PhaseB3c-restart-sync-plan.md)
- [x] **B3d** cleanup after the B3c tests (PR #6): peer-app connect timeout 1 s → 10 s (first-try failures), quick-retry counter resets on progress, `OFFER_DROPPED` with file name; JOIN/LEFT printed first, neutral sender "left · still sharing" / "is back", 🔒 locked message + `/status`; trim input, unknown `/…` commands, `/help`; peer-app startup watchdog (exit 4); reconnect gives up after 10 min (exit 5); server lost: latest % before retrying/waiting, outbox for final events + re-announce + "in sync" line, server waits 3 min before its first sweep; mesh: users being waited for faded "(offline)", "already had it", "mesh offline" view. [Notes](fixes/PhaseB3d-cleanup.md)
- [x] B3c + B3d tests on EC2 (2 server pods, images `:b3d`): first try, input, sender drop + resume (84 %), receiver drop + resume (71 %), file changed, server scaled to 0 during 1 GB, reconnect give-up, E1, Case 4 hash → **pass**. Not run: start grace with the server down > 2 min (T6b), B3c Case 1, E2

**B4: bots that act like real users.** Goal: find weak spots. Bots stop mid-transfer (close the app, crash, stay away) and come back as the **same person** to finish.
Design: **plain Docker containers on the laptop**, one container + one folder per bot (`E:\aperture-bots\bot-N` → `/data`), managed by `tools/bots.sh`; bot-0/1 use a key file, bot-2/3 a seed. (The earlier StatefulSet-per-bot plan was dropped: Docker is faster to change and works the same way on future remote VMs.) Notes, results and findings: [PhaseB4-bots.md](fixes/PhaseB4-bots.md)

- [ ] **B4a** bots + tests with 4 bots 🔄
  - [x] `tools/bots.sh` (`create N`, `up`, `down` = closed the app, `crash` = power cut, `recreate`, `delete [--purge]`, `list`, `logs`, `follow`); Client.java: `BOT_NAME`, `BOT_KEEP_FILES=false`, test files in 1 MB pieces
  - [x] clean stop on SIGTERM (exit 143 in ~5 s) = "closed the app"
  - [x] Tests passed: key-file + seed bot down/up → same key · sender down at 64% → resume · receiver down at 82% → resume · receiver `crash` at 61% → resume · delete a server pod during a send
  - [x] Cross-network: laptop → EC2 host client over IPv6, `relay → direct` (hole punching works across networks)
  - [ ] Check Docker + bots with WSL mirrored mode
  - [ ] Tests left: resume while both receive slots are busy (T7) · away too long (TTL 120 s) → expires cleanly (T4) · both leave (grace 60 s) → "both peers left" (T5)
- [ ] **B4b** fix what B4a found: F7 (bot folders on `E:`), F8 (quiet logs + log size limit), F9 (shutdown line), F10 (print speed), optional quieter F5 log
- [ ] **B4c** 5 bots across networks (3 laptop + 2 EC2), `!send all all` + dashboard open; RAM and disk OK; mesh correct (also closes the Mesh v2 tests); push images `:b4` / `:latest`
- [ ] **B4d** `/logout` (after D2–D3): user command cancels transfers, deletes partial chunks, sends **LOGOUT** (server fails transfers "logged out" at once, removes presence), exit code 6; `bots.sh logout` = marker file `/data/LOGOUT` + stop the bot
- [ ] **B5** remove META3 + one "Phase B code changes" doc

## 5. Dashboard 🔄

Design + mockups: `docs/Dashboard and User App Design/control-plane-and-user-app.md` · Scale ideas: `docs/future-plans/Dashboard-scale-and-history.md` · **Health-first, mesh for users:** [decision 007](decisions/007-mesh-for-users-health-for-admin.md)

- [x] **D1** page + WebSocket: KPIs, peers (online / waiting / offline), live mesh (online peers + live transfers only), transfers (needs attention · waiting for a peer · notable finished), events, chat, today by hour; history counters in Redis (Lua); fixes F1–F6 incl. "both peers left" after 5 min; tested on EC2 with 2 pods (PR #7). [Notes](fixes/PhaseD1-dashboard.md) · [Problems](problems/Phase_D1_Dashboard_Problems_30nov2026.md)
- [ ] **D2 health-first home** (tabs Home · Transfers): key numbers with targets and ↑/↓ vs 10 min ago (hole-punch %, relay %, transfer success, time to connect, RTT), "what changed" (last 10 min), needs attention (with the rule that flagged each), important events, charts with deploy markers, server health (pods, Redis, CPU/memory, + Grafana link). The ring mesh stays as a small **lab view** for the bots
- [ ] **D2 transfer cards + live speed:** peer-app reports speed (smoothed ~3 s) + time left; both users see `file → name  45% · 12.3 MB/s · relay · about 0:21 left` (every 2 s max, and in `/status`); one horizontal card per transfer (from → to, file, progress, MB/s, time left, path), grouped live / waiting / needs attention / finished 24 h; click to open: stage bar, timeline, 60 s speed graph, bytes direct vs relay, hash, resumes, reason (detail loaded on click). Server: `speed` / `eta` in the transfer hash, capped speed list (60 samples), event list per transfer; finished records kept 24 h (today 30 s)
- [ ] **D2 connection events:** peer-app reports per connection (opened, path changed, broke, closed, RTT sample); Redis `conn:<A>:<B>`; mesh lines = connections, not transfers
- [ ] **Redis persistence** (volume + `appendonly yes`): history is lost when EC2 stops (with D2)
- [ ] **D3** (after B4) controls: log bots out/in, scale (RBAC, least privilege), test transfer with file name + size (random content, "same file again" option), admin chat with bots, **chaos tests** (crash a bot, cut a server pod, block hole punching, bring bots back). ⚡ **Ships with a login or tunnel-only access** (no public controls) + audit log
- [ ] **D4** polish: dark "control room" theme, phone width, empty states, errors; extras: **time travel** (rewind the last hour), hole-punch replay per connection, EC2 uptime + cost meter, running image/commit, slots/queue per peer
- [ ] Optional view: 3D mesh (learning / showcase only) → `docs/future-plans/Mesh-3D-view-plan.md`
- [ ] Optional view: Kademlia ID space (simulated) → `docs/future-plans/Kademlia-DHT-id-space-mesh.md`

## 6. CI/CD 💡

Details: `docs/future-plans/CI-CD_plan.md`

- [ ] Build + test on push (GitHub Actions, free for public repos)
- [ ] Build and push Docker images (later: multi-arch amd64 + arm64)
- [ ] Deploy to k3s

## 7. Phase U: user app 💡

Design + mockups: `docs/Dashboard and User App Design/control-plane-and-user-app.md` · [decision 007](decisions/007-mesh-for-users-health-for-admin.md)

- [ ] **U1** web server inside peer-app (`localhost` only) + page: login, online list, chat, send/receive with live speed
- [ ] **U2** "My mesh": my connections only (direct vs relay, live speed, flowing dots), hole-punch replay, "where your file goes"
- [ ] **U3** proof card (+ bytes per path, server byte count)
- [ ] **U4** "Check it yourself" panel
- [ ] **U5** desktop app (Tauri)
- [ ] Duplicate / changed-file check before accept → `docs/ideas/duplicate-file-check.md`

## 8. Phase S: security 💡

After Phase U, except the early items. Plan (with diagrams): `docs/future-plans/security-plan.md` · Holes found: `docs/problems/security-holes-dec2026.md`

- [ ] ⚡ **Early, next EC2 session:** admin pages only via SSH tunnel; close 8080 / 30001 / 30090 in the security group (S3)
- [ ] ⚡ **Early, with D3:** controls only behind a login or tunnel-only access
- [ ] Bot commands only via server-checked `ADMIN_CMD` (S1: today any user can trigger `!send` / `!chat`)
- [ ] Admin = a key on a server list; names locked to keys; new-device alert (S2)
- [ ] TLS on signaling :30000 (S4) · per-user rate limits (S6)
- [ ] Redis password · AWS Session Manager (close port 22) · 2FA + least-scope tokens checked
- [ ] User keys: PIN / OS keychain, recovery code, device keys, revoke a stolen device + "device changed" warning, wipe on reconnect (S5)
- [ ] Later: hardware-bound keys (TPM / Secure Enclave)

---

## Running costs (AWS)

- Account on the **paid plan** since 2026-10-10 (Free Plan ended); credits **~$101 left, valid until 2027-04-12**.
- Main cost: EC2 `m7i-flex.large` (~$0.10 per running hour) + disk + public IPv4. **Stop the clients first, then stop the instance after every session.**
- Budgets: `monthly-safety-budget` ($5, real charges) and `credit-burn` ($30, usage before credits).
- EC2 gets a **new public IP after every start**: update admin's server IP. Bots use the Service name, so they don't care.

---

## Testing tips

- **Open the dashboard safely:** `ssh -i <key>.pem -N -L 8080:localhost:8080 -L 30001:<PRIVATE-IP>:30001 -L 30090:<PRIVATE-IP>:30090 ubuntu@<IP>`, then `http://localhost:8080/dashboard.html` (EC2's private IP stays the same across restarts)
- **F6 test without waiting 5 min:** `kubectl set env deployment/signaling-server BOTH_OFFLINE_GRACE_SECS=60`; afterwards `BOTH_OFFLINE_GRACE_SECS-` to go back to 300
- **Pick the server pod for a client** (cross-pod tests): one SSH tunnel that also runs the port-forwards, then clients connect to `localhost 5001` / `5002`:
  `ssh -i <key>.pem -o ServerAliveInterval=30 -L 5001:localhost:5001 -L 5002:localhost:5002 ubuntu@<IP> "export KUBECONFIG=\$HOME/.kube/config; kubectl port-forward pod/<pod-a> 5001:5000 & kubectl port-forward pod/<pod-b> 5002:5000 & wait"`
- **Which pod a client is on:** `kubectl logs --timestamps <pod> | grep -E "SESSION\] (start|end)"` (current = a start without an end)
- **Expiry test without waiting 30 min:** start the receiver with `PEER_TRANSFER_TTL_SECS=120`
- **Give-up test without waiting 10 min:** start the client with `RECONNECT_GIVE_UP_SECS=60` (exit code 5)
- **Server outage:** `kubectl scale deployment/signaling-server --replicas=0`, later `--replicas=2`
- **peer-app debug logs through the client:** `RUST_LOG=iroh_blobs=debug,iroh_util=debug,iroh=info java … 2>&1 | tee ~/client.log`
- **Same file twice:** only "instant" within ~1 min (blob store GC runs every 60 s); use fresh random files (`head -c 500M /dev/urandom > f.bin`) otherwise
- **Finished transfer records** stay in Redis only 30 s: check them right away, or use the mesh log
- **ISP IPv4 down (IPv6 still works):** Cloudflare WARP gives IPv4 back through IPv6
- **Which path a peer uses:** look for `path::selected` in the peer-app debug log (`ss` can't show Iroh peers: one unconnected UDP socket)
- **Home IPv6 prefix changes every few days:** check `curl.exe -6 -s https://ifconfig.co` each session and update the two EC2 security-group rules

**Client exit codes:** `3` username taken by another session · `4` peer-app never got ready (60 s) · `5` server unreachable too long (default 10 min) · `6` logged out (planned, B4d)

---

## Parked 💤

Not touched until Phase B, Dashboard and CI/CD are done.

| Item | Details |
|---|---|
| Phase C: limits, richer metrics, iroh-gossip experiment | `File-transfer-improvement-plan.md` → Phase C |
| Phase D: iroh-docs shared incident log | `File-transfer-improvement-plan.md` → Phase D |
| **Observability at scale** (20,000+ users): key numbers with targets + alerts, slices (pod, NAT type, app version, region), "what's different about the bad ones", metrics without user IDs, full detail for failures + 1% sample, single-user lookup, connection matrix / group flow instead of a mesh | `docs/future-plans/Dashboard-scale-and-history.md` · [decision 007](decisions/007-mesh-for-users-health-for-admin.md) |
| Swarm distribution (server as tracker first, iroh-docs later) | `docs/future-plans/swarm-distribution-plan.md` |
| Own DHT (Kademlia) | `docs/future-plans/dht-future-plan.md` |
| Self-hosted relay | `docs/future-plans/self-hosted-relay-plan.md` |
| Chat session resumption | `docs/future-plans/Chat-reconnect/Chat-Session-resumption-plan.md` |
| Offline transfer (same Wi‑Fi / hotspot, no internet) + Horizon ideas | `docs/future-plans/` (offline transfer notes) |
| Light bots (peer-app only) + simulated regions (`tc netem`, NAT namespaces) for 200-bot tests | — |
| **NAT lab (after Phase U):** Linux network namespaces + iptables to simulate easy vs symmetric NAT (`MASQUERADE` vs `--random-fully`); test relay vs direct and workarounds (UPnP/PCP, IPv6, port forward). Reusable for `tc netem` chaos tests, CI hole-punching tests and island-mode simulation | — |
| **Exp-M1: multi-link transfer:** two internet links at once (home + phone data) to beat the home upload limit: two sender endpoints, one per link, serving the same blob; receiver downloads from both with iroh-blobs `SplitStrategy`. Iroh multipath keeps backup paths, it does not add bandwidth. **Blocked:** needs a USB or LAN cable for a second link. `SplitStrategy` code is reusable for swarm distribution | — |
| Multi-region bots on free/cheap VMs (Oracle Always Free is ARM: needs arm64 images) | — |
| Elastic IP for EC2 (less needed now: bots use the Service name) | — |
| Read iroh-blobs error codes (permission / limit) instead of the Downloader's "Unable to download" | — |
| First try sometimes fails once ("Unable to download"), retry 1/3 succeeds — seen 1 in 3 on EC2 after the 10 s timeout fix, and again in the D1 tests; logs show relay ping timeouts / home-relay changes. Idea: pass the sender's relay URL as a hint for the **first** fetch only (relay URLs change, so never for resumes) | `fixes/PhaseB3d-cleanup.md` · `fixes/PhaseD1-dashboard.md` |
| Start grace not live-tested (server down > 2 min while a transfer waits) — T6b | `fixes/PhaseB3d-cleanup.md` |
| B3c tests still open: Case 1, E2 | `fixes/PhaseB3c-restart-sync-plan.md` |
| Command list reprinted on every reconnect (B3d leftover) | — |
| Mesh % when the receiver is killed is up to 3 s behind (a dying process can't report); corrected on resume | `fixes/PhaseB3d-cleanup.md` |
| Reconnect give-up can overshoot by one backoff wait (≤ 30 s) | — |
| Auto-relaunch peer-app (+ hints) if it fails at startup or crashes mid-session | — |
| Server ACK for the client's outbox ("in sync" today means "everything was sent") | — |
| Skip peer-app's quick retries when the server says the sender left (needs a "stop retrying, keep data" command) | — |
| Max files a sender serves at once (today unlimited) | — |
| D1 leftovers: clients see their own "joined" line; early "resumed" when only the receiver is back | `fixes/PhaseD1-dashboard.md` → 9 |

Done side tracks:
- Why bots use the relay (same public IP, no hairpin NAT) → explained in `finding-vs-reaching-peers.md`.
- ✅ Laptop ↔ EC2 peer test (real hole punching), WSL mirrored networking, EC2 IPv6 address (done in B4a, 2026-12-15 / 12-19) → `fixes/PhaseB4-bots.md` · `learning-notes/ipv4-vs-ipv6-hole-punching.md`

**Next project after Aperture:** Island mode, a region that loses internet works as its own local network (kept in the `decentralization` repo).

---

## How to use this file

- Start each session here: pick the first unchecked item.
- New idea → add it to **Parked** with details in its own doc (unless it belongs to the current phase).
- Finished → tick it, update the status icon, link the evidence.
