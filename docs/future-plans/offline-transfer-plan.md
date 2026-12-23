# Offline transfer plan: Aperture without the internet

> Status: 💡 **planned** · Starts after B4a (T7, T4, T5) on branch `phase-o1-offline`
> Based on: [Reticulum offline test (2026-12-23)](../Experiments/reticulum-offline-test-2026-12-23.md) · Ideas from: [Reticulum and Aperture](../learning-notes/reticulum-and-aperture.md) (Reticulum by Mark Qvist)

## 1. Goal

Two people on the **same network** (home Wi-Fi with the internet down, a phone hotspot, an office LAN) can **find each other, chat, and send files** with Aperture, with **no internet and no server**.

Later: reach people **across** networks and slow links (LoRa), heading toward island mode.

| Phase | What | Links |
|---|---|---|
| **O1** | Aperture offline on one LAN: discovery, offers, files, 1-to-1 chat + outbox | Wi-Fi, hotspot, Ethernet |
| **O2** | Reticulum bridge: messages, alerts, "file waiting for you" notices | any link Reticulum supports |
| **O3** | LoRa (RNode): long range for messages and tiny files | LoRa |

---

## 2. Decisions

| Decision | Choice | Why |
|---|---|---|
| Order | **O1 first**, Reticulum later | reuses Iroh + iroh-blobs; real files offline fastest; no licence questions |
| Reticulum implementation | decide at **O2**, leaning **Reticulum-rs** (Rust, MIT) | same language as peer-app; standard licence (the original Python one has extra licence conditions) |
| When | after **B4a**, own branch | keeps the roadmap focus rule |
| Auto-accept | **never** | strangers on the same LAN can see you; every offer needs a yes |

---

## 3. What the server does today, and who does it offline

| Job | Today (online) | O1 (offline) |
|---|---|---|
| Who's nearby | server presence (Redis) | **mDNS** in peer-app → `NEARBY` events |
| Offer + accept | `FILE_REQUEST` / `FILE_ACCEPT` / `PEER_INFO` via server | **peer ↔ peer** over a small Iroh protocol `aperture/offer/1` |
| File transfer | iroh-blobs (share / allow / fetch, resume) | **same** ✅ |
| Chat | through the server, not stored | **peer ↔ peer** (`CHAT` on the same protocol) + **local outbox** |
| Connect | relay first, then direct | **direct only**: relays off; mDNS, or a manual `IP:port` |
| Dashboard / mesh | server | **not available offline** (no server) |

---

## 4. How it works (O1)

```mermaid
flowchart LR
    subgraph LAN["🏠 Same network, no internet"]
        subgraph A["💻 Peer A"]
            JA["Java client<br/>--offline"]
            PA["peer-app<br/>relays off · mDNS"]
        end
        subgraph B["💻 Peer B"]
            JB["Java client<br/>--offline"]
            PB["peer-app<br/>relays off · mDNS"]
        end
    end

    JA <-->|stdin / events| PA
    JB <-->|stdin / events| PB
    PA <-. "① mDNS: I'm here" .-> PB
    PA <-- "② aperture/offer/1:<br/>HELLO · OFFER · ACCEPT · CHAT" --> PB
    PA == "③ iroh-blobs: the file" ==> PB
```

1. **Find:** each peer-app announces itself on the LAN (mDNS) and reports nearby peers to Java.
2. **Talk:** a small protocol over Iroh carries `HELLO` (names), `OFFER` / `ACCEPT` / `DECLINE` (files) and `CHAT` (messages).
3. **Move:** on `ACCEPT`, the existing iroh-blobs flow runs: the sender `allow`s, the receiver `fetch`es, with verified chunks and resume.

If mDNS doesn't work (e.g. a phone's own hotspot, see the Reticulum test R2/R3), the user types the other peer's **`IP:port`** once (`/connect`).

---

## 5. The offer protocol (`aperture/offer/1`)

One Iroh connection per peer pair, one message per line (simple text first, like the peer-app protocol):

| Message | From → to | Meaning |
|---|---|---|
| `HELLO\|<name>\|<version>` | both ways, first | "this is me" (name shown to the user next to the key fingerprint) |
| `OFFER\|<id>\|<name>\|<size>\|<hash>` | sender → receiver | "I want to send you this file" |
| `ACCEPT\|<id>` / `DECLINE\|<id>` | receiver → sender | the answer |
| `CHAT\|<msg-id>\|<text>` | either way | a chat message |
| `ACK\|<msg-id>` | either way | "chat message received" (for the outbox) |

Rules:
- Unknown message types are ignored (forward compatible).
- Iroh already authenticates the other side by its key, so nobody can pretend to be a peer you know.
- Limits: max offer size per message line, max chat length, max open offers per peer.

---

## 6. Chat + outbox (O1.3b)

**Goal:** offline 1-to-1 chat that **delivers later** if the other person isn't reachable right now (the "Waiting for path → delivered later" behaviour seen in the Reticulum test).

```mermaid
sequenceDiagram
    participant A as Peer A
    participant OB as A's outbox (file)
    participant B as Peer B
    A->>OB: save CHAT m1 (B not reachable)
    Note over A,B: B appears on mDNS later
    A->>B: CHAT m1
    B-->>A: ACK m1
    A->>OB: remove m1
```

- Every chat message gets an ID and is saved in a small **outbox file** (e.g. `outbox.json` in the data folder) until it gets an `ACK`.
- When the peer **appears** (`NEARBY … up`) or the connection comes back, the outbox is sent again, in order.
- The receiver **ignores duplicates** (same message ID), so retries are safe.
- Messages older than a limit (e.g. 7 days) are dropped with a note ("not delivered").
- Received messages are shown, not stored on any server (there isn't one).

---

## 7. Changes per part

### peer-app (Rust)
| Change | Detail |
|---|---|
| `PEER_OFFLINE=1` | relays **off**, no n0 DNS / pkarr lookup |
| `PEER_BIND_PORT` | fixed UDP port, so one firewall rule is enough (WSL) |
| mDNS | `iroh-mdns-address-lookup` crate (version must match Iroh **1.0.2**) |
| `addr <endpoint-id> <ip:port>` | manual fallback: tell Iroh where a peer is |
| `aperture/offer/1` | new protocol handler: HELLO / OFFER / ACCEPT / DECLINE / CHAT / ACK |
| outbox | save, resend on reconnect, drop after the limit |
| new events | `NEARBY`, `HELLO_FROM`, `OFFER_IN`, `OFFER_ACCEPTED`, `OFFER_DECLINED`, `CHAT_IN`, `CHAT_DELIVERED`, `CHAT_EXPIRED` |

### Java client
| Change | Detail |
|---|---|
| `--offline` | start peer-app with `PEER_OFFLINE=1`, don't connect to the server (later: switch automatically) |
| commands | `/nearby` · `/send <name> <file>` · `/accept <id>` · `/decline <id>` · `/msg <name> <text>` · `/connect <ip:port>` |
| transfers | reuse `TransferStore` / `TransferTracker` for progress + resume (these files use **CRLF**) |
| safety | show name **and key fingerprint** for every offer; never auto-accept |

### Docs
`docs/peer-app-protocol.md` (new commands/events) · `docs/fixes/PhaseO1-offline.md` (results) · roadmap · docs map

---

## 8. Steps (O1)

| Step | What | Test |
|---|---|---|
| **O1.0** | read peer-app endpoint setup + share/allow/fetch + Java's peer-app handling | — |
| **O1.1** | `PEER_OFFLINE`, `PEER_BIND_PORT`, `addr` command | 2 containers on a Docker `--internal` network: `share` → `addr` + `fetch` by hand → file arrives |
| **O1.2** | mDNS + `NEARBY` events | both containers see each other, no IDs typed |
| **O1.3a** | `aperture/offer/1`: HELLO / OFFER / ACCEPT / DECLINE → existing allow + fetch | full offline transfer with accept |
| **O1.3b** | `CHAT` + `ACK` + outbox | chat both ways; stop B, send, start B → delivered |
| **O1.4** | Java `--offline` + commands | the same tests from the Java client |
| **O1.5** | real LAN test, resume test, docs | kill the receiver at 50% → restart → resumes |

Test networks:
- **Docker `--internal`** (no internet at all): `docker network create --internal aperture-offline`
- **Real LAN:** laptop + a second PC on home Wi-Fi with the router's internet unplugged; or the phone hotspot with mobile data off
- WSL: one Hyper-V firewall rule for the UDP port (same idea as the TCP 4242 rule in the Reticulum test)

---

## 9. Security

- **Accept before receiving**, always; show name + key fingerprint.
- **Visibility:** mDNS shares your local address with everyone on the LAN; allow turning announcing off ("hidden" mode, `/connect` only).
- **Limits:** offers per peer, chat length, outbox size.
- **Later (Phase S):** safety codes / QR to verify a key the first time, key pinning.

---

## 10. O2 and O3 (outline, planned after O1)

**O2: Reticulum bridge**
- choose the implementation (Reticulum-rs vs `rnsd`), check its licence, credit the authors
- send chat, alerts and **"file waiting for you" notices (with the hash)** over Reticulum
- when a fast IP path appears → O1 fetch of the file by hash

**O3: LoRa**
- 2 RNode boards; messages + tiny files over km; range test

---

## 11. Risks + open questions

| Risk / question | Plan |
|---|---|
| mDNS inside Docker / WSL | worked for Reticulum in mirrored mode; manual `addr` covers the rest |
| mDNS crate version vs Iroh 1.0.2 | check first in O1.2 |
| Phone hotspot discovery (seen in the Reticulum test) | manual `/connect` |
| No second device that runs Aperture | Docker covers most tests; borrow a second PC for the real LAN test |
| Online ↔ offline switch (sync with the server when the internet returns) | later, not in O1 |
| Group chat | later (e.g. iroh-gossip) |
