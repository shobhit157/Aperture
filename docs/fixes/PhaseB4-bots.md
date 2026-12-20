# Phase B4: bots that act like real users

> Branch `phase-b4-bots` · Started 2026-12-14 · Status: **B4a in progress** (6 of 9 tests passed) · first **cross-network direct transfer** done (2026-12-19) · **direct path proven to be IPv6** (2026-12-19)

## Goal

Find weak spots in Aperture by making bots behave like real users: they close the app, lose power,
stay away, and come back **as the same person** to finish their transfers.

## Decisions

| Decision | Why |
|---|---|
| Bots run as **plain Docker containers on the laptop** for B4a/B4b | fast to change, bot disks on `E:`, same setup as future remote VMs. Docker Desktop's Kubernetes was off and not needed |
| Each bot = **one container + one folder** (`E:\aperture-bots\bot-N` → `/data`) | the folder is the bot's "disk": key, saved offers/fetches, blob chunks, test files |
| **bot-0 / bot-1: key file** (`secret.key`), **bot-2 / bot-3: seed** (`PEER_KEY_SEED`) | tests both identity types; a key file is what real users have |
| Image tag **`:latest`** in scripts, **`:b4`** kept as a record | no file edits when the image changes |
| B4 split: **B4a** bots + tests → **B4b** fix findings → **B4c** 5 bots across networks → **B4d** `/logout` (after D2–D3) | small steps; find problems early |
| **5 bots, not 20** | what matters is *where* bots are (laptop vs EC2 vs other region), not how many. `!send all all` with 5 bots = 20 transfers, enough to test the 2+2 slots |
| Cross-network peer on EC2 runs **on the host, not in k3s** | k3s pods are IPv4-only; the host has the instance's IPv6 address |

## What was built

| Commit | Change |
|---|---|
| `517c618` | **Client.java:** `BOT_NAME` (stable login name, needed because the seed key = seed + name) · `BOT_KEEP_FILES=false` (a bot deletes a received file after saving; safe because every chunk is hash-checked first) · bot test files written in **1 MB pieces** with `long` sizes (a 300 MB file no longer needs 300 MB of memory) |
| `2e6becf` | **`tools/bots.sh`**: `create N`, `up`, `down` (clean stop), `crash` (SIGKILL), `recreate`, `delete [--purge]`, `list`, `logs`, `follow` |

Image: `dummy-client:latest` = `dummy-client:b4` (`13ba7e0d172f`), Docker Hub tags made, **not pushed yet** (push after B4a).

### How a bot is started (inside `bots.sh`)

```bash
docker run -d --name bot-3 --label aperture.bot=1 --restart no \
  --memory 512m --stop-timeout 15 -w /data -v /mnt/e/aperture-bots/bot-3:/data \
  -e BOT_NAME=bot-3 -e PEER_DATA_DIR=/data -e BOT_KEEP_FILES=false \
  -e BOT_FILE_SIZE_MULTIPLIER=30 -e JAVA_TOOL_OPTIONS=-Xmx128m -e PEER_KEY_SEED=… \
  --entrypoint java dummy-client:latest \
  -cp /app/app.jar com.shobhit.Network_lab.Client <EC2-IP> 30000 --bot
```

- `-w /data`: peer-app saves `received_*` files in the current folder, so the bot runs inside its disk
- `--restart no`: a stopped or crashed bot stays away until `up`, like a real user
- seeds live in `E:\aperture-bots\seeds.env`, **outside the repo**

## Test results (2026-12-15, 4 bots on the laptop, server on EC2 with 2 pods)

| # | Test | Result |
|---|---|---|
| — | 4 bots log in as `bot-0` … `bot-3`; folders hold test files (300 MiB / 30 MiB / 30 KiB) and `blobs/` | ✅ |
| 6 | **Identity survives down/up:** bot-0 (key file) `1848be2306…` and bot-2 (seed) `564b01b5a8…` unchanged | ✅ |
| — | **Clean stop:** `docker stop` → exit code **143** (SIGTERM handled) in ~5 s, not force-killed | ✅ |
| 1 | **Sender closes the app** at 64% → 3 quick retries → `🔒 locked: 64% kept, waiting for bot-2` → survived a ~17 min network freeze → sender back → `resuming` → `done OK (direct)` | ✅ |
| 2 | **Receiver (key-file bot) closes the app** at 82% → `[restart] 1 saved transfer(s) found` → `restored (82% kept)` → `resuming from 246.0 MB` → `done OK` | ✅ |
| 3 | **Receiver power cut** (SIGKILL) at ~61% → iroh-blobs rebuilt the valid range from disk (`RangeSet{0..190448}` = 186 MB) → `resuming from 186.0 MB` → `done OK` | ✅ |
| 8 | **Server pod deleted** (receiver's pod) at ~75% → `server lost · 1 transfer(s) continue directly` → reconnected in ~1 s → `done OK`; `TRANSFER_END … done` reached the server and the other pod (via the message broker) | ✅ |
| 7 | Resume while both receive slots are busy | ⏳ |
| 4 | Away too long (TTL 120 s) → expires cleanly | ⏳ needs `PEER_TRANSFER_TTL_SECS` passed through `bots.sh` |
| 5 | Both leave (grace 60 s) → "both peers left" | ⏳ needs `BOTH_OFFLINE_GRACE_SECS=60` on the server |

After every finished transfer the bot printed `[bot] deleted received_…_bot_large.bin (BOT_KEEP_FILES=false)`.

**No Aperture bug found so far.** The resume design from B3b/B3c/B3d held up under user-like behaviour.

### Speed (test 2, from `docker logs -t` timestamps)

| Part | Data | Time | Speed |
|---|---|---|---|
| 25% → 50% | 75 MB | 6.6 s | ~11 MB/s |
| 50% → 75% | 75 MB | 4.2 s | ~18 MB/s |
| resume 246 MB → done | 54 MB | 17.3 s | ~3 MB/s (includes the final export, a second full write) |

Bot ↔ bot on the same laptop goes **direct** over Docker's local network.

## Findings

| # | Finding | Type | Next |
|---|---|---|---|
| F1 | **Home IPv4 is a symmetric NAT** (`mapping_varies_by_dest_ipv4: Some(true)`; relays see a different port each). Still true with WSL mirrored mode, so it is the **router or ISP**, not WSL/Docker. See the IPv6 sections below | finding | check the router's WAN IP: same as public IP = router, `100.64.x.x`/`10.x` = ISP carrier NAT |
| F2 | ~17 min network freeze (`Network is unreachable`) for all bots and the WSL admin; **Windows internet was fine**, the laptop was under heavy load → WSL/Docker networking froze | environment | lighter load (see F7, F8); watch `VmmemWSL` in Task Manager |
| F3 | `docker start` hung during the freeze | environment | restart Docker Desktop if it repeats |
| F4 | Frequent relay ping timeouts; the home relay switches (Mumbai ↔ Europe ↔ US) | watch | parked: relay hint idea; own relay after B4c data. May be linked to F15 (bufferbloat) |
| F5 | `Ignoring connection: … authentication failed` (`router.accept`) seen on bot-3 and on the EC2 host client. **Cause found:** n0's public relay **aps1-1** (`5.223.65.62` / `2a01:4ff:2f0:29c1::1`, port 7842). Not our peers, not our code; Iroh rejects the handshake. Transfers were not affected | **solved** | optional B4b: quieter log for this message |
| F6 | Bot ↔ bot speed ~11–18 MB/s direct; test 1's slowness was the freeze | measured | — |
| F7 | Speed and load likely limited by bot folders on `E:` (WSL → NTFS); the export writes the file a second time | check | B4b: compare `BOTS_DIR=~/aperture-bots`; use `BOT_FILE_SIZE_MULTIPLIER=10` |
| F8 | Logs too noisy (DEBUG) | small fix | B4b: `RUST_LOG=info` + `--log-opt max-size=10m` in `bots.sh` |
| F9 | No "shutting down" line on a clean stop | small fix | B4b |
| F10 | Speed line (`TRANSFER_TIMING`) is read by Java but not printed | small fix | B4b |
| F11 | 20 bots × 332 MB test files would not fit on EC2 | solved | B4c uses 5 bots |
| F12 | Bot memory idle ~21–36 MB (Java heap limit 128 MB) | measured | measure during transfers |
| F13 | The **home IPv6 prefix changes** (e.g. `…8f51:d6b5::/64` on 12-15 → `…8f53:11b9::/64` on 12-19), so the EC2 security-group rules for the home `/64` stop matching | habit | check `curl.exe -6 https://ifconfig.co` each session and update the two rules |
| F14 | Laptop → EC2 ~2.4 MB/s direct (200 MB in 84 s) ≈ **19 Mbps**. Speed test: **23 Mbps down / 15 Mbps up**. So Iroh **fills the home upload**; the limit is the link, not Aperture. Units: speed tests use **Mbps** (megabits), file tools use **MB/s** (megabytes): **MB/s × 8 = Mbps**. The limit only applies across the internet; on the same LAN it is Wi-Fi/Ethernet | measured | compare with an EC2 → laptop transfer (download direction) |
| F15 | **Bufferbloat:** latency **10 ms idle → 200 ms loaded** (speed test) while the upload is full. Does not slow the transfer, but chat/pings lag during big sends | finding | possible fixes: SQM on the router, or cap Aperture's send rate just under the upload |

Useful log tricks found on the way:
- strip colour codes before `grep`: `sed 's/\x1b\[[0-9;]*m//g'`
- live filtering needs `sed -u` and `grep --line-buffered`
- `docker logs -t` adds timestamps (for speed)

## Why we need IPv6: home IPv4 blocks hole punching (symmetric NAT), IPv6 does not

Full explanation: [IPv4 vs IPv6 for hole punching](../learning-notes/ipv4-vs-ipv6-hole-punching.md)

**In short:** with a symmetric NAT on both sides, IPv4 hole punching fails and transfers fall back to the relay.
IPv6 has no NAT (every device has its own public address), so the port stays the same for every destination and hole punching works.

| Step (2026-12-15) | Result |
|---|---|
| Windows has IPv6 (`curl.exe -6 https://ifconfig.co`) | ✅ global address `<home-ipv6>` (plus a temporary privacy address) |
| WSL (default NAT mode) | ❌ no IPv6 (`curl -6` exit 7) |
| WSL **mirrored networking** (`C:\Users\SHOBHIT\.wslconfig`: `[wsl2]` / `networkingMode=mirrored`, then `wsl --shutdown`) | ✅ WSL gets the real LAN IPv4 and IPv6 |
| peer-app (admin) net report | ✅ `udp_v6: true`, `ENDPOINT_ADDRS` includes `[<home-ipv6>]:46856` |
| **Proof of no NAT on IPv6** | ✅ Mumbai and Europe relays both saw **port 46856** → `mapping_varies_by_dest_ipv6: Some(false)` |
| IPv4 for comparison | relays saw ports 15955 and 20313 → `Some(true)` (symmetric) |

Notes:
- mirrored mode warnings seen once: `wsl2.localhostForwarding … no effect` (harmless) and `Failed to start the systemd user session` (watch)
- Docker bots stay IPv4-only (Docker's network); for IPv6 tests the admin client in WSL is the IPv6 peer
- undo mirrored mode: remove the line from `.wslconfig`, then `wsl --shutdown`

## Cross-network test: laptop ↔ EC2 over IPv6 (2026-12-19)

**Goal:** the first transfer between two **different networks** (home behind a symmetric NAT ↔ EC2 Mumbai), and a direct path instead of the relay.

### EC2 IPv6 setup (AWS console, ap-south-1)

| Step | What | Result |
|---|---|---|
| 1 | **VPC → Edit CIDRs → Add new IPv6 CIDR** (Amazon-provided) | VPC got a `/56` |
| 2 | **Subnet → Edit IPv6 CIDRs → Add** a `/64` slice of the `/56` (+ optional "auto-assign IPv6") | subnet got a `/64` |
| 3 | **Route table → add `::/0` → the same internet gateway** as `0.0.0.0/0` | IPv6 can reach the internet |
| 4 | **Instance → Manage IP addresses → Assign new IPv6** (auto). "Assign primary IPv6" **left off**, public IPv4 setting **unchanged** | instance got `<EC2-IPv6>` |
| 5 | **Security group inbound:** Custom UDP `0-65535` + All ICMP-IPv6, source **only the home `/64`** | home can reach EC2 over IPv6, nobody else |

Lessons:
- removing a subnet's IPv6 range fails while "auto-assign IPv6 address" is on: switch it off first
- the instance's **IPv6 address stays the same** after stop/start (the public IPv4 changes)
- cost: **IPv6 addresses are free** on AWS; public IPv4 is charged per hour; data **out** of AWS is charged the same for IPv4 and IPv6, data **in** is free

### Results

| Check | Result |
|---|---|
| `ping -6` laptop → EC2 | ✅ 3/3 replies, **~37 ms** (laptop → Mumbai relay was ~74–95 ms) |
| EC2 client on the host (`openjdk-17-jre-headless`, jar + `peer` copied with `scp`, user `ec2peer`, server at the private IP `172.31.2.158:30000`) | ✅ logged in; dashboard showed `ec2peer joined` |
| **Transfer admin (laptop) → ec2peer (EC2), 200 MB random file** | ✅ `path: relay` → **`path: relay -> direct`** → 25/50/75% → `saved` → **`done OK (direct)`** |
| Dashboard | ✅ solid "direct" line admin ↔ ec2peer during the transfer; event `done (200 MB, direct, 1 min 24 s)` |
| Speed | 200 MB / 84 s ≈ **2.4 MB/s ≈ 19 Mbps** = the home upload limit (see F14) |
