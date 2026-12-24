# Reticulum and Aperture: what I learned and how it fits my goals

> [!IMPORTANT]
> **Credit:** Reticulum is **not my idea or my work.** It was created by **Mark Qvist**, who designed the protocol and wrote the reference implementation, the manual, and apps like **Sideband** and **Nomad Network**.
> I'm writing this note because his work shaped how I think about Aperture's offline and disaster goals.
>
> - Website: <https://reticulum.network>
> - Reference implementation (public mirror): <https://github.com/markqvist/Reticulum>
> - Manual: <https://reticulum.network/manual/>
> - Sideband: <https://github.com/markqvist/Sideband>
> - Support his work: <https://reticulum.network/manual/support.html>
>
> Thanks also to the community projects that build on it (for example Reticulum-rs, RetiNet, microReticulum, MeshChat, Columba).

---

## 1. What Reticulum is (in simple words)

Reticulum is a **networking stack**: a way for devices to find and talk to each other, like the internet's IP, but designed differently.

- **It doesn't need the internet.** It can run over Wi-Fi, Ethernet, LoRa radio, packet radio, serial cables, or over the internet (TCP/UDP) when there is one.
- **It joins different links into one network.** A phone on Wi-Fi can reach a device on a LoRa radio through a node that has both.
- **Addresses come from keys**, not from locations. You reach *who* someone is, not *where* they are plugged in.
- **Everything is encrypted**, and there is no central server, DNS or certificate authority.
- **It works on very slow and unreliable links** and tolerates delay: a message can wait and be delivered later when a path appears.

On top of it:
- **LXMF**: a messaging protocol (delay tolerant, store and forward)
- **Sideband**: a messaging and file app for Android, Linux, macOS and Windows
- **Nomad Network**: a terminal app; can host "propagation nodes" that hold messages for offline users
- **RNode**: LoRa radio hardware/firmware for Reticulum

### How a Reticulum mesh looks

Different links joined into one network. Devices only need **some** path to each other, not the internet.

```mermaid
flowchart LR
    subgraph A["🏠 Island A: Wi-Fi network (no internet)"]
        A1["📱 Phone<br/>(Sideband)"]
        A2["💻 Laptop<br/>(Sideband)"]
        A3["💻 Laptop<br/>(Nomad Network)"]
    end

    subgraph M["📡 LoRa mesh (km range, slow)"]
        L1["📻 RNode"]
        L2["📻 RNode<br/>on a hill"]
        L3["📻 RNode"]
    end

    subgraph B["🏥 Island B: relief camp Wi-Fi (no internet)"]
        B1["📱 Phone"]
        B2["💻 Laptop"]
    end

    T1["🔀 Transport node A<br/>Wi-Fi + LoRa"]
    T2["🔀 Transport node B<br/>Wi-Fi + LoRa"]
    P["📮 Propagation node<br/>holds messages for<br/>people who are offline"]
    SAT["🛰️ Internet / satellite link<br/>(optional, when available)"]

    A1 <--> T1
    A2 <--> T1
    A3 <--> T1
    T1 <-. "LoRa" .-> L1
    L1 <-. "LoRa" .-> L2
    L2 <-. "LoRa" .-> L3
    L3 <-. "LoRa" .-> T2
    T2 <--> B1
    T2 <--> B2
    T2 --- P
    T1 -. "TCP over internet,<br/>if any" .- SAT

    style T1 fill:#f39c12,color:#fff
    style T2 fill:#f39c12,color:#fff
    style P fill:#8e44ad,color:#fff
    style SAT fill:#7f8c8d,color:#fff
```

- **Solid lines** = fast local links (Wi-Fi / Ethernet)
- **Dotted lines** = slow long-range links (LoRa), good for messages and alerts
- **Transport nodes** have two kinds of link and pass traffic between them, so a phone in Island A can message a phone in Island B with no internet
- The **propagation node** keeps messages for someone who is offline and delivers them when they come back (store and forward)
- An **internet or satellite link** can join the mesh when one exists, but nothing depends on it

---

## 2. How it aligns with Aperture's goals

Aperture's goal: **files go straight between people, survive failures, and keep working when the network around them is broken** (heading toward island mode for disasters).

| Aperture goal | Reticulum's idea | Alignment |
|---|---|---|
| Identity = a key on your own device, no accounts | addresses derived from keys | ✅ same philosophy (Iroh does this too: "dial keys, not IPs") |
| No central point that can fail | no central servers or authorities | ✅ Aperture still uses a signaling server today; offline mode would remove that need |
| Keep working when the internet is gone | built to work without the internet | ✅ exactly the offline / island mode goal |
| Work across different kinds of links | one network over Wi-Fi, LoRa, radio, TCP… | ✅ Aperture today is IP-only; this shows how to go beyond |
| Survive interruptions (resume) | delay tolerant, store and forward | ✅ similar spirit: Aperture resumes transfers, LXMF delivers later |
| Private by default | encryption is mandatory | ✅ Aperture's files are encrypted (Iroh/QUIC) |
| **Fast transfer of big files** | works from very slow to fast links, but optimised for resilience | ⚠️ different focus: Aperture (Iroh + iroh-blobs) is built for big files at high speed |

**In short:** Reticulum and Aperture want the same kind of world, where people can communicate without depending on a few central services. Reticulum is strongest at **reaching anyone over any link**; Aperture is strongest at **moving big files fast** where an IP path exists.

---

## 3. What I tested

See [Reticulum offline test (2026-12-23)](../Experiments/Offline_Transfer/reticulum-offline-test-2026-12-23.md).

Short version: Sideband on my laptop (WSL) and Android phone exchanged messages
- over home Wi-Fi with **automatic discovery**, and
- over my phone's **hotspot with no internet**, using a direct TCP link,

and a message sent while there was no path was delivered automatically once the path appeared.

---

## 4. How Aperture might use these ideas (not decided yet)

A **hybrid**, each tool for what it does best:

```mermaid
flowchart TB
    subgraph S["👤 Sender"]
        SA["Aperture<br/>(Iroh + iroh-blobs)"]
        SR["Reticulum"]
    end

    subgraph R["👤 Receiver"]
        RA["Aperture<br/>(Iroh + iroh-blobs)"]
        RR["Reticulum"]
    end

    SR -. "① small notice over ANY link (even LoRa):<br/>'photo.jpg for you, hash abc…'" .-> RR
    RR -. "② accept" .-> SR
    SA == "③ big file over a FAST IP path:<br/>same Wi-Fi, Wi-Fi link or internet<br/>(waits until one exists)" ==> RA
    RA -- "④ hash check: abc… ✅" --> RA

    style SA fill:#b7410e,color:#fff
    style RA fill:#b7410e,color:#fff
    style SR fill:#2c3e50,color:#fff
    style RR fill:#2c3e50,color:#fff
```

| Path | Tool | Carries |
|---|---|---|
| Fast (IP: LAN, Wi-Fi link, internet) | **Iroh + iroh-blobs** | big files, resume, verified chunks |
| Slow / mixed (LoRa, no IP, offline) | **Reticulum** | messages, alerts, small files, "file waiting" notices |

Example: when only a slow link connects two people, a small notice ("Shobhit has photo.jpg for you, hash …") goes over Reticulum, and the big file goes over Iroh when a fast path appears. The file's **hash** links the two.

Details will go in `future-plans/offline-transfer-plan.md` (to write).

---

## 5. Respecting the licence

The original Python implementation has its **own licence terms** (since April 2025 they include extra conditions, for example about use with AI systems and about harm). Before using any Reticulum code in Aperture, I will:

- **read the current licence** of the implementation I use and follow it,
- **credit** the original author and any community implementation,
- consider community implementations with standard open-source licences (for example **Reticulum-rs**, Rust, MIT) if they fit better.

Using Sideband as a user to learn and test, as in my experiment, is different from copying or bundling the code.

---

## 6. What I'm taking away

- **"No internet" isn't the problem; "no shared link" is.** If devices share any link, they can talk.
- **Discovery isn't always possible** (my phone's own hotspot), so a manual "connect to this IP:port / scan this QR" fallback is needed.
- **Messages and files have different needs**: messages can go over any link, even slow ones; big files need fast links or need to wait.
- **Delay tolerance is powerful** for disasters: deliver later instead of failing.
- **Identity first, location second** is the right base for a resilient network.

---

## Sources

- Reticulum website and manual: <https://reticulum.network>, <https://reticulum.network/manual/>
- Reticulum source (mirror): <https://github.com/markqvist/Reticulum>
- Sideband: <https://github.com/markqvist/Sideband>
- Community implementations list: <https://github.com/lorien/awesome-reticulum>
