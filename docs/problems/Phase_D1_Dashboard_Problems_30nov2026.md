# D1 Part 7: EC2 test notes

**Date:** 2026-11-30 · **Branch:** `d1-dashboard` · **Status:** first test run, issues found

> [!NOTE]
> This is the first real run of the D1 dashboard on EC2. The dashboard parts worked. A transfer problem showed up
> that is **not caused by D1**, plus a few dashboard changes to make. Everything to investigate is listed below.

---

## Contents

1. [Setup](#setup)
2. [What works](#what-works)
3. [Issue 1: first fetch of a new file always fails](#issue-1-first-fetch-of-a-new-file-always-fails)
4. [Issue 2: mesh sometimes shows admin as offline](#issue-2-mesh-sometimes-shows-admin-as-offline)
5. [Issue 3: mesh should show only live transfers](#issue-3-mesh-should-show-only-live-transfers)
6. [Issue 4: mesh label hidden behind the server](#issue-4-mesh-label-hidden-behind-the-server)
7. [Issue 5: no command to cancel a transfer](#issue-5-no-command-to-cancel-a-transfer)
8. [Other notes](#other-notes)
9. [Still to test](#still-to-test)

---

## Setup

| Part | Details |
|---|---|
| Server | EC2 (k3s), 2 `signaling-server` pods on the D1 image (`shobhit3718/signaling-server:d1` = `:latest`) |
| Server instance IDs | `90ad6801`, `e9bf01c7` |
| Clients | `admin` + `admin2`, **both on the laptop (WSL)**, jar from `d1-dashboard`, server `15.207.254.2:30000` |
| Pages | `dashboard.html` (27,727 bytes) + `mesh.html` (18,277 bytes), served from `~/mesh-web` with `python3 -m http.server 8080` |
| Bots | none (bot Deployment not running) |

---

## What works

```diff
+ Both server pods log: Subscribed to mesh:changed and dashboard:feed
+ Dashboard connects (live), KPI tiles, peers (2 admins), mesh with both users
+ Chat panel: join / leave / chat from both admins (also a test user "alice")
+ Recent events: joins are routine, so not under Important (as designed)
+ Retrying / waiting states reach Redis, the dashboard and mesh.html (both pages agree)
+ Sender handles receiver leave / rejoin: "still sharing (up to N min)", "admin2 is back"
```

---

## Issue 1: first fetch of a new file always fails

> [!CAUTION]
> **Not caused by D1** (happens in the client / peer-app before the server is involved), but it blocks the
> transfer tests. The first attempt for every new file is reported as failed, then loops every minute.

### What we saw

**Receiver (admin2):**

```diff
  [recv] test-40mb.bin <- admin   accepted (40.0 MB, blobs)
  [recv] test-40mb.bin <- admin   fetching
- [recv] test-40mb.bin <- admin   retrying 1/3 in 5s (download error: Unable to download 0d03fe16…a4b5)
- [recv] test-40mb.bin <- admin   retrying 2/3 in 10s (download error: Unable to download 0d03fe16…a4b5)
- [recv] test-40mb.bin <- admin   retrying 3/3 in 20s (download error: Unable to download 0d03fe16…a4b5)
- [recv] test-40mb.bin <- admin   🔒 locked: 0% kept, waiting for admin (30 min left)
  [recv] test-40mb.bin <- admin   resuming
- [recv] test-40mb.bin <- admin   retrying 1/3 in 5s (download error: Unable to download 0d03fe16…a4b5)
  … (loops about every minute)
```

**Sender (admin), normal:**

```diff
+ [send] test-40mb.bin -> admin2   preparing (40.0 MB)
+ [send] test-40mb.bin -> admin2   requested (40.0 MB)
+ [send] test-40mb.bin -> admin2   accepted, allowing
+ [send] test-40mb.bin -> admin2   ready, admin2 is fetching
```

**When admin sends the same file again**, it finishes at once:

```diff
+ [recv] test-40mb.bin <- admin   resuming from 40.0 MB
+ [recv] test-40mb.bin <- admin   saved as received_99f0943f_test-40mb.bin
+ [send] test-40mb.bin -> admin2   done OK
```

> [!WARNING]
> **Key clue:** `resuming from 40.0 MB` means admin2 **already had the whole file**. The bytes most likely arrived
> during the first attempt, but the fetch was reported as failed and `0% kept`. So the bug is probably in **how the
> end of the download is detected or reported**, not in the connection itself.

### Things to investigate

**1. Is it D1?**
- [ ] Switch the server to `:b3d` and repeat with a **new** file:
  ```bash
  sudo k3s kubectl set image deployment/signaling-server signaling-server=shobhit3718/signaling-server:b3d
  ```
- [ ] Same failure on `:b3d` → not D1. Works on `:b3d` → compare the server changes in the
  `FILE_REQUEST` / `FILE_ACCEPT` / `PEER_INFO` path.

**2. What does peer-app actually see?**
- [ ] Start admin2 with debug logs and capture the lines around the first `retrying 1/3`:
  ```bash
  RUST_LOG=iroh=debug,iroh_blobs=debug java -cp target/Network_lab-0.0.1-SNAPSHOT.jar com.shobhit.Network_lab.Client 15.207.254.2 30000
  ```
- [ ] Same for admin (sender): any incoming connection, `authentication failed`, or allow-list rejection?
- [ ] Find the exact error behind `Unable to download`: connect, request, verify, store, or "not found"?

**3. Did the data really arrive the first time?**
- [ ] After the first failure, **before** re-sending: check admin2's blob store in `~/.aperture/admin2/`.
  Is the blob complete?
- [ ] Check peer-app's restored state (`fetches.json`) for that hash: what % does it record?
- [ ] Why does the client print `0% kept` if the store has the data? (progress vs. stored bytes)

**4. Where is "failed" decided?**
- [ ] peer-app fetch code: what counts as success? Is the final done event sent?
- [ ] Is an error raised **after** all bytes arrive (sender closes the connection at the end, export to file fails,
  hash check)?
- [ ] Client: which peer-app event triggers `retrying`? Is a normal "connection closed" after completion treated
  as an error?

**5. Is it this setup?**
- [ ] In earlier B3 tests, where did admin2 run: same laptop, or another machine / EC2?
- [ ] Repeat with admin2 on EC2 (or another machine): same failure?
- [ ] Two peer-apps in one WSL: do their ports or direct addresses clash? Does the fetch go direct, via relay,
  or nowhere?

**6. Why does the resend work instantly?**
- [ ] Same file → same hash → the receiver finds the complete blob → `resuming from 40.0 MB` → done.
  This confirms the store already had it. Does it also explain the sender's old transfer turning `done OK`?

---

## Issue 2: mesh sometimes shows admin as offline

> [!CAUTION]
> During retries, the dashboard mesh sometimes drew **admin as offline** (faded, dotted circle) although admin was
> online and chatting.

### Things to investigate

- [ ] Is admin missing from the `peers` list at that moment?
  Browser DevTools → **Network** → **WS** → messages → look at `peers.list`.
- [ ] Presence: does `online_users_v2` keep admin during retries? Watch it while it happens:
  ```bash
  sudo k3s kubectl exec -it deploy/redis -- redis-cli zrange online_users_v2 0 -1 withscores
  ```
- [ ] Does the client's heartbeat (`PING`) slow down or stop while peer-app is busy retrying?
- [ ] Page logic: the mesh marks anyone who is in a transfer but **not** in `peers.list` as offline. Is there a
  short gap between `snapshot`/`update` (every 250 ms) and `peers` (every 2 s), e.g. right after a re-login?
- [ ] Confirm `peers.more` is `0` (the cap is not the cause with 2 users).

---

## Issue 3: mesh should show only live transfers

> [!IMPORTANT]
> **Decision:** the mesh shows only **live** transfers. Waiting transfers (sender or receiver gone) belong in lists,
> not on the mesh.

| Transfer state | On the mesh | Where else |
|---|---|---|
| moving (direct / relay) | ✅ yes | — |
| retrying | ✅ yes (still live) | Needs attention |
| waiting for sender / receiver | ❌ no | Transfers → **Needs attention**; each user's own app (Phase U) |
| done / failed | ❌ no (or a short fade) | Notable finished, Recent events |

Offline peers then appear only in the **Peers** list ("offline · others waiting"), not on the mesh.

### To do

- [ ] 6d change: skip `waiting` transfers when drawing lines; don't add offline peers to the mesh.
- [ ] Decide: keep a short fade for done / failed, or remove them at once?
- [ ] `mesh.html`: same rule, or leave it as the old view?

---

## Issue 4: mesh label hidden behind the server

> [!CAUTION]
> With 2 peers opposite each other, the transfer curve passes near the server, and its label (`retry 3/3`) is
> drawn **under** the server circle.

- [ ] 6d change: draw the server circle **before** the transfer lines and labels.

---

## Issue 5: no command to cancel a transfer

> [!CAUTION]
> A stuck transfer keeps retrying every minute until the TTL (30 min). There is no way to stop it from the client.

peer-app already supports `cancel <id>` (B2b-2); the Java client has no `/cancel`.

- [ ] Add `/cancel <id>` (and maybe `/cancel all`) to the client:
  - cancel in peer-app
  - tell the server: `TRANSFER_EVENT|id=…|state=failed|reason=cancelled`
  - free the local send / receive slot
- [ ] Show the transfer id in `/status`, so it can be cancelled.
- [ ] Dashboard: a `cancelled` failure kind (today it would count as `other`).

> [!TIP]
> Planned for **B4**, together with the bot logout / login commands.

---

## Other notes

| Topic | Note |
|---|---|
| Old pods | Pods from 88 days ago (`Error` / `Completed`) are harmless. Clean up: `sudo k3s kubectl delete pod <name>` |
| kubectl | Plain `kubectl` shows nothing; use `alias k='sudo k3s kubectl'` (add it to `~/.bashrc`) |
| Old mesh copy | EC2 `~/mesh.html` (14,741 bytes) is old; the served one is `~/mesh-web/mesh.html` |
| Laptop disk | ~3.4 GB free: avoid 1 GB test files; the Docker Desktop update failed for lack of space |
| Clock | EC2 and WSL show UTC; India time = UTC + 5:30 |

---

## Still to test

- [ ] Small transfer completes → Direct rate, Today by hour, events `started` / `done`
- [ ] Kill the sender mid-transfer → waiting → resumed → `done (…, paused 1×)` in **Important** + **Notable finished**
- [ ] A failed transfer (expired) → **Failed today** + kind
- [ ] Reload the page → events and joins come back, chat does not
- [ ] Admins on **different pods** → the dashboard still shows everything
- [ ] `mesh.html` still works as before
