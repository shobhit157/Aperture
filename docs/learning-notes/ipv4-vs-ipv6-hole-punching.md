# IPv4 vs IPv6 for hole punching: why Aperture needs IPv6

> Written 2026-12-15 after the B4a tests. Evidence from Aperture's own peer-app network reports.
> Short version: **at home, IPv4 hole punching fails (symmetric NAT); IPv6 has no NAT, so it works.**

## The problem in one picture

```mermaid
flowchart LR
  subgraph IPv4 [IPv4: shared address + NAT]
    L4[laptop :48432] --> R4[home router / ISP NAT]
    R4 -->|to Mumbai relay| P1[public :15955]
    R4 -->|to Europe relay| P2[public :20313]
  end
  subgraph IPv6 [IPv6: own address, no NAT]
    L6[laptop :46856] --> F6[home firewall]
    F6 -->|to Mumbai relay| Q1[same address :46856]
    F6 -->|to Europe relay| Q2[same address :46856]
  end
```

On IPv4 the public port **changes with every destination**, so the port a relay sees is useless to a peer.
On IPv6 the port **stays the same**, so a peer can use it.

## Why IPv4 has NAT at all

- IPv4 has only ~**4.3 billion** addresses, fewer than the devices in the world.
- So many devices **share one public address**. The router (or the ISP) keeps a translation table:
  "laptop port 48432 goes out as public port 15955".
- **Symmetric NAT** = a **new public port for every destination**. It is common in ISP carrier-grade NAT
  (many customers on one address) and corporate firewalls. Reasons: simple per-connection tables, easy logging,
  strictness, or just the device default. Nobody does it to block P2P; it is a side effect.

## Why hole punching fails with symmetric NAT

1. The relay sees you as `public-ip:15955` and tells your peer.
2. Your NAT used **15955 only for the relay**. Toward your peer it picks a **different port**.
3. The peer's packets knock on the wrong port → dropped.
4. If **both** sides are symmetric, nobody can guess the other's next port (~65,000 choices) → **relay**.

If only **one** side is symmetric and the other is open (e.g. a server with a public IP and UDP allowed),
it usually still works: the open side just replies to whatever port the packets came from.

## Why IPv6 fixes it

- IPv6 has ~**3.4 × 10³⁸** addresses: every device gets its **own public address**. Nothing is shared, nothing is translated.
- Protection comes from a **firewall** instead ("allow replies to what I started, block the rest").
  Hole punching works with that: both sides send first, so each firewall lets the other's replies in.

**Analogy:** IPv4 + NAT is an office with **one postal address** and a receptionist who rewrites every envelope;
a *symmetric* receptionist gives each letter a different return box. IPv6 is a street where **every flat has its own address**,
plus a doorman who only lets in visitors you invited.

## Evidence from Aperture (peer-app net report, 2026-12-15)

| | Mumbai relay saw | Europe relay saw | Iroh's verdict |
|---|---|---|---|
| **IPv4** | `<home-ipv4>:15955` | `<home-ipv4>:20313` | `mapping_varies_by_dest_ipv4: Some(true)` → **symmetric** |
| **IPv6** | `[<home-ipv6>]:46856` | `[<home-ipv6>]:46856` | `mapping_varies_by_dest_ipv6: Some(false)` → **no NAT** |

- The symmetric IPv4 result stayed **with WSL mirrored mode** (WSL's own NAT removed), so it comes from the
  **home router or the ISP**, not WSL/Docker.
  To tell which: if the router's WAN IP equals the public IP, it's the router; if it is `100.64.x.x`–`100.127.x.x` or `10.x`, it's the ISP.
- The ISP provides IPv6 (Windows and, with mirrored mode, WSL both have a global IPv6 address).

## What it means for Aperture

| Pair | Expected path |
|---|---|
| home (symmetric IPv4) ↔ server with public IP + UDP open | direct on IPv4 (one open side is enough) |
| home ↔ home, both symmetric, **IPv4 only** | **relay** |
| home ↔ home, **both have IPv6** | **direct over IPv6** |
| one side blocks UDP entirely (some offices) | relay (over HTTPS) |

- **IPv6 rescues most of the hard cases.** IPv6 is widespread in India (big ISPs like Jio and Airtel use it heavily).
- The **relay stays as the safety net**. Files stay end-to-end encrypted on it, it's just slower.
- Iroh already tries IPv6 when available; Aperture's job is to **run where IPv6 is visible**:
  - native user app: automatic
  - WSL: mirrored mode
  - Docker: IPv6 must be enabled
  - EC2: IPv6 must be added to the VPC

## Plan

1. ✅ Laptop has IPv6 inside WSL (mirrored mode); peer-app reports `udp_v6: true`
2. ⏳ **C2:** add IPv6 to EC2 → laptop ↔ EC2 **direct over IPv6** (the real proof)
3. ⏳ Laptop ↔ EC2 over IPv4 with UDP allowed in the security group (one open side)
4. ⏳ Dashboard (D2): show **direct % split by IPv4 / IPv6**, so we measure how many connections IPv6 saves
5. Later: own relay near users, if the numbers show many relayed connections

## How to check any machine

```bash
curl -6 -s --max-time 5 https://ifconfig.co ; echo " (exit $?)"    # has IPv6?
ip -6 addr | grep global                                            # global IPv6 address?
# peer-app net report (look for udp_v6, mapping_varies_by_dest_ipv4 / _ipv6):
RUST_LOG=iroh::net_report=debug PEER_BINARY_PATH=… java … Client <server> 30000 2>&1 | tee ~/netreport.log
grep -o -E "mapping_varies_by_dest_ipv[46]: [A-Za-z()]+" ~/netreport.log | sort | uniq -c
```
