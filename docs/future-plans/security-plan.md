# Security plan: protecting both the admin side and the user side

> [!NOTE]
> **Status:** 💡 planned (written 9 Dec 2026). Main work is **Phase S, after Phase U**, with two early exceptions (see §6).
> Holes found in the code: [security-holes-dec2026.md](../problems/security-holes-dec2026.md).
> File data is already safe: Iroh encrypts it end to end and it never touches the server.
> The gaps are on the **control side** around it, and on the **devices**.

---

## 1. The big picture

Two kinds of people, one network. Each side gets its own protections, and the network between them is protected for both.

```mermaid
flowchart TB
    subgraph ADMIN["🛠️ Admin side (whoever runs the network)"]
        AL["💻 Admin laptop<br/>admin key · SSH key · cloud tokens"]
        DB["📊 Dashboard + metrics"]
        K8["☸️ k3s on EC2<br/>server pods · Redis · bots"]
    end

    subgraph NET["🌐 Network"]
        SIG["🖥️ Signaling server :30000<br/>who's online · chat · who sends to whom"]
        P2P["🔐 Files: direct P2P<br/>Iroh QUIC, end-to-end encrypted ✅"]
    end

    subgraph USER["👤 User side (everyone)"]
        UD["📱 User device<br/>identity key · received files"]
        UA["🖥️ User app (localhost only)"]
    end

    AL -- "🔒 SSH tunnel only" --> DB
    AL -- "🔑 admin key + 🔒 SSH key" --> K8
    DB --- K8
    K8 --- SIG
    UA --- UD
    UD -- "🔑 name = key · 🔒 TLS" --> SIG
    UD <== "already safe" ==> P2P

    style P2P fill:#27ae60,color:#fff
```

| Layer | Admin side | User side |
|---|---|---|
| **Who you are** | admin = a **key** on a server list, not the name "admin" | name **locked to a key**; device keys; revoke if stolen |
| **Getting in** | dashboard, metrics, pages **only through an SSH tunnel**; later login + RBAC | PIN / OS keychain to unlock the key |
| **On the wire** | SSH tunnel; TLS on signaling | TLS on signaling; files already encrypted by Iroh |
| **Limits** | RBAC least privilege; audit log | rate limits per user |
| **If a device is stolen** | kill-switch list (revoke admin key, rotate SSH / cloud keys) | revoke that device key; contacts warned |
| **Data** | secrets in k8s Secrets; Redis internal + password | local-first; share only with consent |

---

## 2. What can go wrong

| Who | Threat | Today |
|---|---|---|
| Anyone online | opens the dashboard / metrics on the public IP | ❌ ports 8080, 30001, 30090 public, no login (S3) |
| Any connected user | makes **all bots** send large files with a chat line | ❌ bots don't check who sent `!send` / `!chat` (S1) |
| Any connected user | logs in as `admin` or as someone else | ❌ names aren't tied to keys (S2) |
| Someone on the network path | reads chat and who-sends-to-whom | ❌ signaling (30000) is plain text (S4) |
| Thief with a user's device | logs in **as that user**, reads received files | ❌ key is a plain file (S5) |
| Thief with the admin's laptop | controls the cluster, AWS, Docker Hub, GitHub | ⚠️ depends on what's saved on it |
| Anyone | floods the server with messages or transfers | ❌ no rate limits (S6) |

---

## 3. Admin side

### 3.1 Admin pages: never public (S3)

```mermaid
flowchart LR
    L["💻 Admin laptop<br/>localhost:8080 / 30001 / 30090"] == "🔒 SSH, port 22, key only" ==> E["☁️ EC2"]
    E --> P1["📄 pages :8080"]
    E --> P2["📊 dashboard WebSocket :30001"]
    E --> P3["📈 metrics :30090"]
    X["🌍 Anyone else"] -. "❌ ports closed" .-x E
```

```bash
# EC2 private IP stays the same across stop/start; the public IP doesn't
ssh -i ~/.ssh/<key>.pem -N \
  -L 8080:localhost:8080 \
  -L 30001:<PRIVATE-IP>:30001 \
  -L 30090:<PRIVATE-IP>:30090 \
  ubuntu@<PUBLIC-IP>
# then open http://localhost:8080/dashboard.html
```

- Security group: keep **22** (key-only) and **30000**; delete **8080, 30001, 30090** (and any Grafana port).
- Works from any IP (an IP allow-list doesn't, because the home IP keeps changing).
- Later: **AWS Session Manager** port forwarding, so 22 can be closed too.

### 3.2 Admin = a key, and bot commands only through the server (S1, S2)

```mermaid
sequenceDiagram
    participant A as 🛠️ Admin (admin key)
    participant X as 👤 Any other user
    participant S as 🖥️ Server
    participant B as 🤖 Bots

    A->>S: !send all all large (signed with admin key)
    S->>S: key on the admin list? ✅
    S->>B: ADMIN_CMD|send|all|all|large
    S->>S: audit log: who, what, when
    B->>B: obey (only ADMIN_CMD from the server)

    X->>S: chat "!send all all large"
    S->>S: not an admin key ❌
    S-->>X: sent as normal chat only
    Note over B: bots ignore !send / !chat inside chat lines
```

- The server keeps a list of **admin public keys** (k8s Secret), using the B0 identity keys.
- Bots stop reading commands out of chat lines; they obey only `ADMIN_CMD` lines **from the server**.

### 3.3 D3 controls
- **Login required** (or tunnel-only access) **before** any control exists.
- **RBAC least privilege:** only `get/list pods` and `patch deployments/scale` in the `aperture` namespace; no delete, no secrets.
- **Audit log** of every action.

### 3.4 Infrastructure
- SSH: key-only, keys in `~/.ssh` with `chmod 400`.
- Redis: internal only (ClusterIP) + **password** (`requirepass`) + persistence.
- Secrets in k8s Secrets, never in yaml files or git.
- Docker Hub / GitHub tokens with the **smallest scope**; **2FA** on AWS, GitHub and Docker Hub.
- AWS budgets and alerts (already set).

### 3.5 Admin laptop stolen: kill-switch

```mermaid
flowchart LR
    T["💻❌ Admin laptop stolen"] --> K1["1. Remove its key<br/>from the admin list"]
    K1 --> K2["2. New EC2 SSH key pair<br/>update authorized_keys"]
    K2 --> K3["3. Rotate AWS keys,<br/>Docker Hub + GitHub tokens"]
    K3 --> K4["4. Check CloudTrail +<br/>k8s audit for misuse"]
```

---

## 4. User side

### 4.1 Name = key (S2)

```mermaid
sequenceDiagram
    participant U as 👤 user2 (key 076c…)
    participant F as 🎭 Impostor (key 9a1f…)
    participant S as 🖥️ Server

    U->>S: login "user2", proves key 076c…
    S->>S: first time → lock user2 = 076c… 🔒
    S-->>U: welcome ✅
    F->>S: login "user2", proves key 9a1f…
    S->>S: user2 is locked to 076c… ❌
    S-->>F: refused
```

- The server stores only the **public key**, no personal data.
- The app shows every name with its short ID (`user2 · 076c…063e`), so a different key is visible.

### 4.2 Protect the key on the device (S5)
- Key locked with a **PIN / passphrase**, or kept in the **OS keychain**
  (Windows Credential Manager / DPAPI, macOS Keychain, Linux Secret Service).
- Later: **hardware-bound keys** (TPM, Secure Enclave) that can't be copied off the device.
- The app recommends **full-disk encryption** (BitLocker / FileVault) for received files.

### 4.3 Stolen device: identity key + device keys (S5)

```mermaid
flowchart TB
    ID["🔑 Identity key = the person<br/>kept offline: recovery code or another device"]
    ID -- signs --> D1["💻 Laptop device key"]
    ID -- signs --> D2["📱 Phone device key"]
    D2 -. "📱❌ phone stolen" .-> R["User revokes the phone key<br/>(from the laptop or the recovery code)"]
    R --> S1["🖥️ Server refuses the phone key"]
    R --> S2["👥 Contacts see: device changed"]
    R --> S3["📱 If it reconnects: wipe local keys"]
    D1 --> OK["✅ Laptop keeps working, same identity"]
```

- Transfers already expire after 30 min, so old ones can't be resumed for long.
- Alert when a name logs in from a **new device**.

### 4.4 On the wire and abuse (S4, S6)
- **TLS** on the signaling port (30000), so chat and metadata are encrypted too (files already are).
- **Rate limits** per user: messages, transfer offers and logins per minute.

### 4.5 Data
- Local-first + consent-based requests: see
  [Dashboard-scale-and-history.md → 5](Dashboard-scale-and-history.md#5-data-ownership-and-consent-phase-u).

> [!IMPORTANT]
> **Honest limit:** a device that is stolen **while unlocked and running** can be used until it is revoked.
> That's true for every app, so **fast revocation** matters as much as the PIN.

---

## 5. Holes → fixes

```mermaid
flowchart LR
    S1["S1 anyone can command bots"] --> F1["ADMIN_CMD via server"]
    S2["S2 admin / names are just names"] --> F2["admin = key · name = key"]
    S3["S3 admin ports public"] --> F3["SSH tunnel · close ports"]
    S4["S4 signaling plain text"] --> F4["TLS on :30000"]
    S5["S5 key is a plain file"] --> F5["PIN / keychain · device keys · revoke"]
    S6["S6 no rate limits"] --> F6["per-user limits"]
```

---

## 6. Order

Security is the **last phase (Phase S, after Phase U)**, except two cheap items that can't safely wait.

```mermaid
flowchart LR
    NOW["⚡ Early exceptions<br/>S3 tunnel + close ports (next EC2 session)<br/>D3 ships with login or tunnel-only"] --> B4["B4 bots"]
    B4 --> D23["D2–D3 dashboard"]
    D23 --> B5["B5"] --> D4["D4"] --> CI["CI/CD"] --> U["📱 Phase U<br/>user app"]
    U --> S["🛡️ Phase S: security<br/>S1 · S2 · S4 · S5 · S6<br/>+ Redis password, Session Manager"]
    S --> HW["Later: hardware-bound keys"]

    style NOW fill:#e67e22,color:#fff
    style S fill:#c0392b,color:#fff
```

| When | What |
|---|---|
| **Next EC2 session** | SSH tunnel; close 8080, 30001, 30090 (S3) |
| **D3** | controls only with a login or tunnel-only access |
| **B4 (optional)** | if B4 rewrites the bot commands anyway, make them server-checked `ADMIN_CMD` (S1) then |
| **Phase S (after Phase U)** | admin = key + name = key + new-device alert (S2); TLS (S4); rate limits (S6); PIN / keychain, recovery code, device keys, revoke (S5); Redis password; Session Manager |
| **Later** | hardware-bound keys |

> [!WARNING]
> Until Phase S, **any connected user can trigger large bot transfers** (S1) and **log in as any name** (S2).
> Fine for a test network with known users; not before real users join.
