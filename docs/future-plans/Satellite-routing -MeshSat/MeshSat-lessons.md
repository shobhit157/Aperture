# MeshSat: lessons for Aperture and Island Mode

> [!NOTE]
> Research note, 5 Dec 2026. Not part of the current roadmap.
> D1 → B4 come first. This is a list of ideas to borrow later.

## What MeshSat is

MeshSat is an open-source gateway (Go, GPLv3) that runs on a Raspberry Pi. It takes a message from a **Meshtastic LoRa mesh** and sends it out over whatever link is still working:

- Iridium satellite (RockBLOCK 9603 SBD / 9704 IMT)
- cellular SMS
- APRS packet radio
- ZigBee, BLE, TCP, MQTT

A **Reticulum** routing layer underneath picks the path by cost. There is also an Android app and an optional self-hosted **MeshSat Hub** (MQTT + client certificates) for managing many nodes.

> [!IMPORTANT]
> MeshSat carries **short text messages only**. LoRa is very slow and an Iridium message is a few hundred bytes.
> It **cannot** move Aperture's files. We borrow its **ideas**, not its links.

## Ideas to borrow for Aperture

| # | MeshSat idea | Aperture version | When |
|---|--------------|------------------|------|
| 1 | Delivery ledger + retries + dead-letter queue with backoff | Failed-after-all-retries list → dashboard "Needs attention"; client reconnect backoff + max tries | D1 / B4 |
| 2 | Free paths first, paid paths last | Prefer direct/LAN, relay as fallback; add a "relay bytes" counter next to direct rate | D2 |
| 3 | Rules: what may cross which path | Priority class per message type: chat/alerts on any path, big files only on fast paths | Horizon |
| 4 | Satellite pass prediction (schedule sends) | Queue/hold a transfer while a peer is expected back instead of failing it (simple predictive routing) | Horizon |
| 5 | Hub over MQTT + client certificates, remote commands | D3 controls (bots in/out, scale, admin chat); use client certs to secure commands | D3 |

### 1. Delivery ledger + dead-letter queue (do first)

```diff
+ every transfer/message has: status, retry count, last error
+ after max retries → move to "dead-letter" list (Redis), not just "failed"
+ dashboard "Needs attention" reads the dead-letter list
+ client reconnect: exponential backoff + give up after N tries with a clear message
- client retries forever every 30 s (seen after stopping EC2)
```

### 2. Free first, paid last

- In Aperture, "paid" = **relay** (uses relay bandwidth, slower).
- Track `relay_bytes` vs `direct_bytes` per transfer, so the dashboard shows the real "cost".

### 3. Path rules (Horizon)

| Traffic | Allowed paths |
|---------|---------------|
| Chat, alerts | any (incl. satellite / LoRa / DTN) |
| Small files (≤ 5 MB) | fast paths, satellite, DTN |
| Big files | fast paths only (direct, LAN, Wi-Fi Direct/Aware, relay) |

## For Island Mode (separate project)

MeshSat fits Island Mode very closely:

- **Inside the island:** fast local sharing (Iroh over LAN / Wi-Fi Direct/Aware).
- **Out of the island:** text and alerts via LoRa mesh → MeshSat/Reticulum → satellite or SMS.

> [!TIP]
> Case study plan: read MeshSat's code (Go) and Reticulum's docs alongside the planned IPFS case study.

## Next steps

- [ ] D1 / B4: dead-letter list + reconnect backoff (idea 1)
- [ ] D2: relay vs direct bytes counter (idea 2)
- [ ] D3: client-cert security for controls (idea 5)
- [ ] Island Mode: MeshSat + Reticulum case study

## Links

- [MeshSat on GitHub](https://github.com/cubeos-app/meshsat)
- [Elektor: MeshSat project page](https://www.elektormagazine.com/labs/meshsat-meshtastic-to-iridium-satellite-bridge-with-pass-prediction)
- [MeshSat Android (F-Droid)](https://f-droid.org/packages/net.meshsat.android/)
