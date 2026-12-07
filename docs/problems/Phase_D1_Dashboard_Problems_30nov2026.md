## Issue 1: receiver could not download from the sender — ✅ SOLVED (2026-12-01)

> [!TIP]
> **Root cause:** the ISP's DNS (via Windows → WSL) did not resolve `dns.iroh.link`, the address book
> Iroh uses to find other peers. **Fix:** make WSL use public DNS (`1.1.1.1`, `8.8.8.8`).
> Not caused by the D1 server, the dashboard, or two peers on one laptop.

---

### 1. What happened first (30 Nov)

Setup: `admin` and `admin2`, both on the laptop (WSL), server on EC2 (D1 image).

The **sender** looked normal:

```diff
+ [send] small-20mb.bin -> admin2   preparing (20.0 MB)
+ [send] small-20mb.bin -> admin2   requested (20.0 MB)
+ [send] small-20mb.bin -> admin2   accepted, allowing
+ [send] small-20mb.bin -> admin2   ready, admin2 is fetching
```

The **receiver** never got a single byte and looped forever:

```diff
  [recv] small-20mb.bin <- admin   accepted (20.0 MB, blobs)
  [recv] small-20mb.bin <- admin   fetching
- [recv] small-20mb.bin <- admin   retrying 1/3 in 5s (download error: Unable to download 1e81fd28…f113)
- [recv] small-20mb.bin <- admin   retrying 2/3 in 10s (download error: Unable to download 1e81fd28…f113)
- [recv] small-20mb.bin <- admin   retrying 3/3 in 20s (download error: Unable to download 1e81fd28…f113)
- [recv] small-20mb.bin <- admin   🔒 locked: 0% kept, waiting for admin (30 min left)
  [recv] small-20mb.bin <- admin   resuming
- [recv] small-20mb.bin <- admin   retrying 1/3 in 5s (download error: Unable to download 1e81fd28…f113)
  … (repeats about every minute until the 30 min TTL)
```

The dashboard and `mesh.html` showed it correctly (both peers "waiting", "reconnecting 3/3").

---

### 2. What we thought at first (wrong leads)

| Idea | Why we thought it | Why it was wrong |
|---|---|---|
| "The data arrived, only the end was reported as failed" | After a second `/send` of the same file, the receiver said `resuming from 20.0 MB` → `done OK` | The second `/send` was typed in **admin2's** window. admin2 shared its **own copy** of the file (same laptop, same path), so its store got the file locally. The stuck download found it there. The data never came from admin. |
| "The sender's allow-list rejects admin2" | `Unable to download` can mean "not allowed" | Possible, but the client hides `EVENT:PEER_REJECTED` (it is in the "quiet events" list), so we couldn't tell from the screen. The debug log later showed the receiver never even reached the sender. |
| "Two peers on one laptop can't connect" | Same public IP and same WSL IP for both | Not the cause: after the DNS fix they connected on the same laptop (relay, then direct). |
| "The D1 server broke it" | D1 was new | D1 only added one line in `FILE_REQUEST` (name + size for the dashboard). The address hand-off is unchanged. |

---

### 3. Finding the real cause (1 Dec)

Each admin ran from its own folder with Iroh debug logging, saved to a file:

```bash
cd ~/aperture-test/admin2
RUST_LOG=iroh=debug,iroh_blobs=debug java -cp …/Network_lab-0.0.1-SNAPSHOT.jar \
  com.shobhit.Network_lab.Client <EC2-IP> 30000 2>&1 | tee ~/aperture-test/admin2.log
```

admin2's log (admin's endpoint ID starts with `fa5ec80ccf`):

```diff
- DnsAddressLookup{lookup_id=fa5ec80ccf origin_domain=dns.iroh.link.}: DNS lookup failed … Failed to resolve TXT record
- Address Lookup failed: All address lookup services failed or produced no results
- connecting relay_url=None ip_addresses=[]
- Failed to connect No addressing information available
- Failed to publish to pkarr … https://dns.iroh.link/pkarr … dns error: Resolve failed, IPv4: Failed to resolve
+ Pong received from relay server … rtt=159ms          (the relay itself was reachable)
```

DNS checks in WSL:

| Check | Result |
|---|---|
| `cat /etc/resolv.conf` | `nameserver 10.255.255.254` (WSL forwards to Windows → ISP) |
| `getent hosts google.com`, `github.com`, `euc1-1.relay.n0.iroh.link` | ✅ resolve |
| `getent hosts dns.iroh.link` | ❌ nothing |
| `dig +short dns.iroh.link` (ISP DNS) | ❌ nothing |
| `dig +short @1.1.1.1 dns.iroh.link` | ✅ `49.13.207.244` |
| `dig +short @8.8.8.8 dns.iroh.link` | ✅ `49.13.207.244` |

**So DNS worked for everything except `dns.iroh.link`**, and only through the ISP's DNS.
Public DNS answered it. The ISP (public IP `49.36.x.x`) blocks or cannot resolve that name.

---

### 4. Why a transfer can't work without the fix

How a peer finds another peer in Iroh (`presets::N0`):

```
  sender's peer-app                         dns.iroh.link (address book)
  ─────────────────  publish (pkarr):      ┌──────────────────────────────┐
  "ID fa5ec80c… is reachable at   ───────► │ fa5ec80c… → relay euc1-1,    │
   relay euc1-1 + 49.36.185.35:49819"      │             49.36.185.35:… │
                                           └──────────────────────────────┘
                                                        ▲
  receiver's peer-app                                   │ look up (DNS TXT)
  ───────────────────                                   │
  server tells it only: "fetch hash X from ID fa5ec80c…"┘
  → looks up fa5ec80c… → gets relay + IPs → connects → downloads
```

What Aperture passes between peers today: **only the sender's endpoint ID** (plus the hash).
The receiver must turn that ID into an address with the lookup above.

With the ISP blocking `dns.iroh.link`:

1. **Publish fails:** neither peer can put its address in the book (`Failed to publish to pkarr`).
2. **Lookup fails:** the receiver can't get the sender's address (`Failed to resolve TXT record`).
3. **Nothing to dial:** `connecting relay_url=None ip_addresses=[]` → `No addressing information available`.
4. iroh-blobs tries its only provider (the sender), fails, and reports `Unable to download <hash>`.
5. The client retries 3 times, waits, retries again — **forever**, because the lookup fails the same way every time.

Chat keeps working because it goes over TCP to the signaling server, which needs no Iroh lookup.
The relay itself was reachable — the problem was only **finding out which relay / IP the sender uses**.

---

### 5. The fix (applied in WSL)

`/etc/wsl.conf` — added at the end (keep the existing `[boot]` and `[user]` sections):

```ini
[network]
generateResolvConf = false
```

`/etc/resolv.conf` — replaced:

```bash
sudo rm -f /etc/resolv.conf
echo -e "nameserver 1.1.1.1\nnameserver 8.8.8.8" | sudo tee /etc/resolv.conf
```

Then from Windows: `wsl --shutdown`, and reopen WSL. Check:

```bash
cat /etc/resolv.conf          # nameserver 1.1.1.1 / 8.8.8.8
getent hosts dns.iroh.link    # prints an address
```

Why `generateResolvConf = false`: otherwise WSL rewrites `/etc/resolv.conf` on every start and points it
back at Windows → ISP DNS. This only changes WSL; Windows itself still uses the ISP's DNS.

---

### 6. Result after the fix

The stuck transfer from before was restored by peer-app and finished on its own:

```diff
+ [recv] net-test-30mb.bin <- admin   restored (0% kept)
+ [recv] net-test-30mb.bin <- admin   resuming
+ [recv] net-test-30mb.bin <- admin   path: relay
+ [recv] net-test-30mb.bin <- admin   25%
+ [recv] net-test-30mb.bin <- admin   path: relay -> direct
+ [recv] net-test-30mb.bin <- admin   50%
+ [recv] net-test-30mb.bin <- admin   75%
+ [recv] net-test-30mb.bin <- admin   saved as received_12f4a2c5_net-test-30mb.bin
+ [recv] net-test-30mb.bin <- admin   done OK (direct)
```

This also tested B3c restart sync (restored → resumed) and Iroh hole punching (relay → direct).

Dashboard after the transfer:

| Panel | Value |
|---|---|
| Direct rate | **100 %** (last 100 · 1 direct · 0 relay) |
| Resumed today | **1** (survived a drop) |
| Notable finished | `net-test-30mb.bin · admin → admin2 · 31 MB · direct · 28 min 6 s` — `resumed · paused 1×` |
| Recent events (Important) | waiting for sender … → receiver left, waiting for receiver → resumed → done (31 MB, direct, 28 min 5 s, paused 1×) |

---

### 7. Lessons and follow-ups

> [!IMPORTANT]
> **Aperture's transfers depend on Iroh's DNS address book.** Any user whose ISP or network blocks
> `dns.iroh.link` gets working chat but failing transfers — with only `Unable to download` as a hint.

- [ ] **B4/B5:** the server passes the sender's **full address** (endpoint ID + relay URL + direct addresses)
      with `FILE_REQUEST` / `PEER_INFO`, and peer-app uses it when fetching. Then no DNS lookup is needed.
      The client already knows its own relay and addresses (`relay: https://euc1-1…`, `EVENT:ENDPOINT_ADDRS`).
- [ ] Later: run our own address lookup (pkarr / DNS) on EC2 — also useful for island mode.
- [ ] Clearer error: "could not find the sender's address (DNS lookup failed)" instead of `Unable to download <hash>`.
- [ ] Show `PEER_REJECTED` (now hidden by the client's quiet list) so allow-list problems are visible.
- [ ] Document the debug command for admins: `RUST_LOG=iroh=debug,iroh_blobs=debug … | tee file.log`.
- [ ] Testing rule: each test user runs from its **own folder**; only type `/send` in the sender's window.


---

## Issues 2–10: found in the first EC2 test (1 Dec) — ✅ fixed or moved

> [!TIP]
> All fixes were tested on EC2 on 7 Dec 2026 (2 pods, admin and admin2 on different pods).
> Details of each fix: [PhaseD1-dashboard.md](../fixes/PhaseD1-dashboard.md#6-fixes-after-the-first-ec2-test-f1f6)

| # | What we saw | Status | Fix |
|---|---|---|---|
| 2 | admin sometimes shown offline on the mesh | ✅ not seen again | **F5**: covered by F1 (mesh draws only peers the server lists as online/waiting); watched in all tests |
| 3 | waiting transfers drawn as lines on the mesh | ✅ fixed | **F1**: mesh shows only live transfers; waiting ones go to the new **"Waiting for a peer"** section |
| 4 | transfer labels hidden behind the server circle | ✅ fixed | **F1**: draw order server → lines → peers → labels |
| 5 | no way to cancel a transfer | ➡️ B4 | `/cancel` command |
| 6 | "waiting for sender (27 min)", "(26 min)"… once a minute | ✅ fixed | **F2**: Lua returns PAUSED (5) only for the first `waiting` of a pause |
| 7 | "resumed at 0%" | ✅ fixed | **F3**: % only when above 0 |
| 8 | a 30 MiB file shown as 31 MB | ✅ fixed | **F4**: 1 MB = 1,048,576 bytes, big = 1 GiB (server + page) |
| 9 | a user can send a file to themselves | ➡️ B4 | send-to-self check |
| 10 | no easy way to see Iroh's debug output | ➡️ B4 | document the debug command; show `PEER_REJECTED` |

**New rule added (F6):** when **both** peers are offline, the transfer fails after `BOTH_OFFLINE_GRACE_SECS`
(default 5 min) with **"both peers left"**, instead of waiting the full 30 min. Tested: fail, client cleanup on return
(`removed: no longer active on the server`), and timer cancelled when one peer comes back in time.

---

## Notes from the 7 Dec tests (open)

> [!WARNING]
> **Redis has no persistence.** After stopping and starting EC2, the history was empty ("none in the last 0 finished").
> All counters, history and events live only in memory. → **D2:** volume + `appendonly yes` in `k8s-redis.yaml`.

- [ ] **Own join echoed:** each client prints its **own** `>>> <name> joined the chat`. Cosmetic. → B4
- [ ] **Early "resumed":** when only the **receiver** comes back while the sender is still offline, the dashboard shows
      "resumed at 33%", then "waiting for sender" a minute later. Cosmetic. → B4
- [ ] **Retry hiccup at start:** sometimes `retrying 1/3` right after `fetching`, before any path is found; it then connects
      by itself. Watch whether it happens often. → B4
- [ ] **Event order:** "both peers offline" can appear before "receiver left" (when the sender left first). Correct, just unusual.
- [ ] **Scale:** many live transfers and a long history need a better view →
      [Dashboard-scale-and-history.md](../future-plans/Dashboard-scale-and-history.md)
