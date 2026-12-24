# Experiment: Reticulum / Sideband messaging without internet (2026-12-23)

> Status: **messages ✅ · files ✅ · voice ✅** over home Wi-Fi and phone hotspot (no internet) · tested 2026-12-23 and 2026-12-25
> Goal: see whether peer-to-peer communication works with **no internet**, over different links, before designing offline mode for Aperture.

## Why
Aperture today needs the internet to **find** a peer (signaling server on EC2 + n0 relays), even when the file itself goes direct.
Reticulum is a networking stack that works over any link (Wi-Fi, Ethernet, TCP/UDP, LoRa, serial) and needs no central server.
Sideband is a messaging + file app built on it. Testing it shows what "no internet" communication looks like in practice.

## Setup

| Part | What |
|---|---|
| Laptop | Windows + WSL (Ubuntu), **WSL mirrored networking** on |
| Laptop software | `pipx install sbapp` (Sideband) and `pipx install rns` (Reticulum tools), inside WSL |
| Reticulum version | `rnsd` **1.6.2** |
| Phone | Android, Sideband APK from the official GitHub releases (not on Play Store / F-Droid) |
| Laptop config | `~/.reticulum/config` (desktop Sideband has no connectivity switches; it uses the system Reticulum config) |

Why WSL and not Windows: Reticulum's automatic LAN discovery (AutoInterface) is not supported on Windows; it is on Linux.

## Tests

| # | Network | How peers connect | Result |
|---|---|---|---|
| R1 | Home Wi-Fi (router) | **AutoInterface** (automatic LAN discovery) | ✅ messages both ways; `rnstatus` → `Peers: 1 reachable` |
| R2 | **Phone hotspot**, mobile data off | AutoInterface | ❌ `Peers: 0 reachable`; message stuck at "Waiting for path" |
| R3 | **Phone hotspot**, mobile data off | **TCP link**: laptop listens on port 4242, phone connects | ✅ messages both ways, instant; `TCPServerInterface → Clients: 1` |

Bonus result in R3: the message sent during R2 ("Waiting for path") was **delivered automatically** once the TCP link came up (delay-tolerant).

## How R3 was set up

**1. Laptop: add a TCP server interface** to `~/.reticulum/config` (backup first: `cp ~/.reticulum/config ~/.reticulum/config.bak`), below the AutoInterface section:

```
  [[TCP Server Interface]]
    type = TCPServerInterface
    enabled = yes
    listen_ip = 0.0.0.0
    listen_port = 4242
```

**2. Windows: allow port 4242 into WSL.** In mirrored mode, WSL has its own Hyper-V firewall that blocks incoming connections, even with Windows Defender Firewall off. Admin PowerShell:

```powershell
New-NetFirewallHyperVRule -Name "Reticulum-4242" -DisplayName "Reticulum TCP 4242 (WSL)" -Direction Inbound -VMCreatorId '{40E0AC32-46A5-438A-A0B2-2B479E8F2E90}' -Protocol TCP -LocalPorts 4242
```

Remove later with `Remove-NetFirewallHyperVRule -Name "Reticulum-4242"`.

**3. Laptop: run Reticulum on its own, then Sideband** (3 WSL terminals):

```bash
rnsd -v                  # terminal 1: Reticulum daemon (shared instance)
sideband                 # terminal 2: Sideband connects to rnsd
ss -tlnp | grep 4242     # terminal 3: should show rnsd LISTEN on 0.0.0.0:4242
rnstatus                 # interfaces, peers, TCP clients
```

**4. Phone:** hotspot on (mobile data off) → laptop joins the hotspot → laptop IP from `ip -br addr | grep UP` → in Sideband *Connectivity*, connect over TCP to `<laptop-hotspot-IP>:4242`.

**5. Check:** `rnstatus` → `TCPServerInterface … Clients: 1`, `Shared Instance … Serving: 1 program`. Announce on both devices, then send messages.

## File tests (2026-12-25)

Between the Android phone and the laptop (Sideband in WSL), same setups as R1 and R3.

| # | Network | What | Sent → received |
|---|---|---|---|
| F-1 | Home Wi-Fi (AutoInterface) | image (screenshot) | ~2 s |
| F-2 | Home Wi-Fi (AutoInterface) | PDF document | ~2 s |
| F-3 | **Phone hotspot, no internet** (TCP link) | **voice message (18.40 KB)** | instant |
| F-4 | **Phone hotspot, no internet** (TCP link) | PNG screenshot | ~5 s |
| F-5 | **Phone hotspot, no internet** (TCP link) | image (screenshot) | ~1 s |

All arrived complete. Times are rough, read from Sideband's "Sent" and "Received" timestamps.

**Voice playback on the laptop** first failed with `PyOggError: The OpusFile library wasn't found` ("Playback was requested, but no audio data was loaded"). The message had arrived; WSL was only missing the Opus libraries. Fix:

```bash
sudo apt install -y libopusfile0 libopus0 libogg0
```

Then restart Sideband. (Recording voice on the laptop may also need `libopusenc0`.)

## Findings

| # | Finding | Meaning for Aperture |
|---|---|---|
| R-F1 | No internet is needed at all; only a **shared link** between devices | offline mode is about discovery + links, not the internet |
| R-F2 | AutoInterface **works inside WSL with mirrored mode** (multicast discovery reached the phone) | good for testing offline features in WSL |
| R-F3 | On the **phone's own hotspot**, discovery fails (phone is router + peer). Most likely an Android limit, not confirmed | offline design needs a **manual / direct connect** fallback, not only discovery |
| R-F4 | A **direct TCP link** works around R-F3 | "connect to this IP:port" (or QR) is a needed feature |
| R-F5 | WSL mirrored mode has a **separate Hyper-V firewall**; inbound needs `New-NetFirewallHyperVRule` | applies to any WSL service that must accept connections (Aperture LAN mode too) |
| R-F6 | Running **`rnsd` separately** is more stable than letting Sideband start Reticulum (`rnstatus` showed "No shared RNS instance" after closing Sideband; "Serving 0 programs" before) | run the network stack as its own service, apps connect to it |
| R-F7 | After **changing networks** (hotspot ↔ home Wi-Fi), AutoInterface showed 0 peers until restart | offline mode must handle network changes (re-scan / restart discovery) |
| R-F8 | Messages are **delay tolerant**: queued while no path, delivered when a path appears | useful model for store-and-forward in island mode |
| R-F9 | Licence: the original Python Reticulum has an **anti-AI clause** (since April 2025). Reticulum-rs (Rust) is MIT | check before using Reticulum code in Aperture |
| R-F10 | Files and voice work offline too (images, PDF, voice), in seconds on Wi-Fi/hotspot. Voice playback in WSL needs the Opus system libraries (`libopusfile0`) | offline file transfer is practical on a LAN; any audio feature needs Opus libs on Linux |

## Not tested yet
- Large files (e.g. 50–100 MB) and how long they take
- Home router with the internet cable unplugged (R1 without internet)
- Someone else's hotspot (both devices as normal clients)
- LoRa (RNode)

## Cleanup after testing
- Stop Sideband and `rnsd` (Ctrl+C); hotspot off; mobile data on
- Turn Windows Defender Firewall back on if it was turned off; the WSL port rule can stay
