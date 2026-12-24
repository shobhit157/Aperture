# Aperture

### Send files straight to each other.

When you send a file today, it usually goes up to someone's server first and then down to your friend. Aperture skips that. A small server only helps two computers **find each other**. After that, the file goes **directly** from one to the other whenever the network allows it, and through an **encrypted relay** when it doesn't.

```mermaid
flowchart LR
    A["💻 Client A<br/>(sender)"]
    B["💻 Client B<br/>(receiver)"]
    S["🖥️ Server<br/>helps them meet"]
    R["🔁 Relay<br/>backup path"]

    A -- "① I want to send B a file" --> S
    S -- "② here's how to reach A" --> B
    A == "③ file goes directly ✅" ==> B
    A -. "④ only if direct fails" .-> R
    R -. "still encrypted" .-> B
```

And if something goes wrong halfway (Wi-Fi drops, someone closes the app, even the server goes down), **the transfer doesn't start over**. It picks up where it stopped.

![Live mesh demo (sample data)](docs/images/mesh-demo.gif)

> [!NOTE]
> Aperture is a personal project, not a finished app yet. Today it runs as a command-line client, with test bots keeping the network busy and a **live dashboard** to watch it all. A simple app for everyone is planned.

---

## Why it matters

The internet relies on a few big servers. When they go down, or when a whole area gets cut off after a storm or an earthquake, people lose the ability to share anything at all.

Aperture is a step toward the other way. It starts with direct transfers that survive failures, and is heading toward **devices that can find each other and share on their own**, even when the network around them is broken.

---

## Direct when possible, relay when not

Most home internet hides computers behind a router (NAT), so two computers can't simply call each other. Aperture uses **hole punching**: both sides reach out at the same moment, so their routers let the connection through.

- 🛣️ **Direct first:** a transfer starts on a relay so it can begin right away, then switches to a direct path as soon as one is found.
- 🌐 **IPv6 helps:** IPv6 has no NAT, so hole punching usually works. Some IPv4 routers use a strict NAT that blocks it; then the transfer **stays on the relay**. It still works and is still encrypted.
- 🚀 **Speed:** a transfer can only go as fast as the sender's **upload** allows. On the same local network it's much faster.

How this was tested: [B4 notes](docs/fixes/PhaseB4-bots.md) · [why IPv4 vs IPv6 matters](docs/learning-notes/ipv4-vs-ipv6-hole-punching.md).

---

## The big picture: one network, two screens

Everyone uses the **same network**: the same small server to meet, and the same engine on each computer to move files. On top of it sit **two screens for two kinds of people**.

```mermaid
flowchart TB
    subgraph NET["🌐 The Aperture network"]
        S["🖥️ Server<br/>who's online · chat · who sends to whom<br/>(never touches files)"]
        U1["💻 User 1<br/>file engine"]
        U2["💻 User 2<br/>file engine"]
        B["🤖 Test bots"]
        U1 <== "files go direct when possible" ==> U2
        U1 -. meet .- S
        U2 -. meet .- S
        B -. meet .- S
    end
    D["📊 Dashboard<br/>for whoever runs the network"] -- "watches everything" --> S
    APP["📱 User app<br/>for everyone"] -- "runs on your own computer" --> U1
```

| | 📊 Dashboard | 📱 User app |
|---|---|---|
| **For** | whoever runs the network (me, for now) | anyone who wants to send files |
| **Runs** | a web page from the server | on **your own computer**, in your browser |
| **Shows** | the **whole** network: everyone, every transfer, health | only **your** chats, **your** files, **your** path |
| **Can do** | watch now; later safe controls (restart bots, scale, test transfers) | chat, send files directly, check that it really went direct |
| **Status** | ✅ live view done · controls next | 💡 designed, comes later |

---

## 📊 The dashboard (done)

One page shows the whole network as it happens:

- 👥 **Who's online**, and who others are waiting for
- 🕸️ **A live map** of every file on its way, with how much has arrived
- ⏸️ **Waiting for a peer:** transfers paused because someone left, and how long they'll wait
- ⚠️ **Needs attention:** transfers that are retrying, or failed recently
- 📜 **Recent events:** started, paused, resumed, done or failed, with sizes and times
- 📊 **Counts:** done and failed today, how many went direct, how many survived a drop

It only **watches**; it never changes anything. Next it gets **network health** (are the servers and connections OK?) and **safe controls** for the test bots.
Details: [D1 dashboard](docs/fixes/PhaseD1-dashboard.md).

---

## 📱 The user app (planned)

The goal: **anyone** downloads one program, opens their browser, and sends files directly to a friend. No account, no upload to a cloud.

![User app mockup: a direct transfer finished, with proof](docs/Dashboard%20and%20User%20App%20Design/images/user-app-direct-v2.png)

*Design mockup with example data: the sender's screen on the left, the receiver's on the right.*

**How it would work:**
1. Download **one file** and run it. Your browser opens a page that runs **only on your computer**.
2. Pick a name. You get a key that stays the same every time, so others know it's really you.
3. See who's online and chat.
4. **Drag a file onto a person.** It goes straight to their computer, and the screen tells you if it went **direct** or through the **relay**, and how fast.
5. If the Wi-Fi drops or they close the app, it **waits and resumes** from where it stopped.

**Don't just trust it, check it:** after a transfer, a **proof card** shows the path, the other computer's address, and that **0 bytes** went through the server. A "Check it yourself" panel explains how to confirm this with your own tools: the file's fingerprint matches on both computers, and your network monitor shows the data going straight to your friend.

Later it becomes a normal **desktop app** you install.

---

## Watching it live

The mesh (in the demo above) shows every transfer as it happens.

| You see | It means |
|---|---|
| ⚪ Circle | A user (a person or a test bot) |
| ➡️ Arrow | A file on its way, with how much has arrived |
| 🟢 Green | Sent **directly**, computer to computer |
| 🟠 Orange dashed | A direct path wasn't possible, so it goes through a **relay** (still encrypted) |
| 🟡 Yellow dotted | The connection dropped and it's **reconnecting** |
| 🟣 Purple dashed | The other side left, and the file is **saved and waiting** for them |
| ◌ Faded circle | That user is **offline** |
| ⚪ "already had it" | They already had this file, so nothing was sent |

---

## What you can count on

- 🔒 **Private:** files are encrypted, and the file data never passes through or stays on a server
- 🛣️ **Direct when possible:** hole punching finds a direct path; if the network blocks it, an encrypted relay carries the file instead
- ✅ **Complete:** every piece is checked, so a broken or changed file can't arrive
- 🔁 **Resumes:** if anything stops, it continues from the same spot (it waits up to 30 minutes for the other side)
- 🛟 **Keeps going:** transfers already running finish even if the server goes down
- 🧹 **Never stuck:** if **both** people leave, the transfer is cancelled after 5 minutes and cleaned up on both sides when they return

Each of these was tested by breaking it on purpose: [transfer tests](docs/fixes/PhaseB3d-cleanup.md) · [dashboard tests](docs/fixes/PhaseD1-dashboard.md#7-ec2-tests-7-dec-2026) · [bots that act like real users](docs/fixes/PhaseB4-bots.md).

---

## Your data stays yours

- **No accounts**, passwords or emails. Your identity is a key on **your** computer.
- **Files never touch the server.** Received files, your history and your transfers in progress stay on your computer.
- The server only knows **who's online right now** and **who is sending to whom**, and forgets it when you leave or the transfer ends.
- **Chat** goes **through the server** today (not peer-to-peer yet). It is passed on live and not stored. Peer-to-peer chat is planned.
- **Later:** the network keeps only anonymous summaries. If it ever needs more, it will **ask you first**, and you decide ([plan](docs/future-plans/Dashboard-scale-and-history.md#5-data-ownership-and-consent-phase-u)).

---

## Where it's heading

```mermaid
flowchart LR
    T["✅ Direct transfers<br/>that survive failures"] --> D1["✅ Live dashboard"]
    D1 --> B4["🔄 Many bots<br/>at once"]
    B4 --> D2["📊 Health +<br/>safe controls"]
    D2 --> CI["⚙️ Automatic<br/>build & deploy"]
    CI --> U["📱 User app<br/>for everyone"]
    U --> F["🌱 Later: share from many peers,<br/>keep working when an area is cut off"]

    style T fill:#27ae60,color:#fff
    style D1 fill:#27ae60,color:#fff
    style B4 fill:#f39c12,color:#fff
```

👉 [Roadmap](docs/roadmap.md) · [How it's built](docs/README.md) · [Dashboard & user app design](docs/Dashboard%20and%20User%20App%20Design/control-plane-and-user-app.md)

---

## Credits

- **[Iroh](https://iroh.computer)** by [n0](https://n0.computer): Aperture is built on it. It connects peers and moves the files.
- **[Reticulum](https://reticulum.network)** by **Mark Qvist**: inspired Aperture's plans for working without the internet. No Reticulum code is used in Aperture. More in [Reticulum and Aperture](docs/learning-notes/Reticulum-and-Aperture.md).

---

**Built with:** Rust · Iroh · Java · Redis · AWS SNS/SQS · Docker · Kubernetes (k3s) · Prometheus · Grafana
