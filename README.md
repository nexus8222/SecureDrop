# SecureDrop LAN Enterprise v2.5

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Python: 3.10+](https://img.shields.io/badge/Python-3.10%2B-brightgreen.svg)](https://www.python.org/)
[![FastAPI](https://img.shields.io/badge/Framework-FastAPI%20%2B%20uvloop-009688.svg)](https://fastapi.tiangolo.com/)
[![React 18](https://img.shields.io/badge/Frontend-React%2018%20%2B%20Vite%20%2B%20Tailwind-61dafb.svg)](https://react.dev/)
[![SQLite WAL](https://img.shields.io/badge/Database-SQLite%20WAL-003B57.svg)](https://www.sqlite.org/wal.html)
[![Zero-Knowledge E2EE](https://img.shields.io/badge/Security-Zero--Knowledge%20AES--GCM%20256-success.svg)](https://en.wikipedia.org/wiki/Galois/Counter_Mode)

**SecureDrop LAN Enterprise** is an ultra-fast, air-gapped local network file transfer, zero-disk live streaming, and collaboration platform. It enables phones, laptops, and workstations across the same Wi-Fi or Ethernet network to exchange **10 GB–100 GB+ payloads at full Kernel TCP line speed** — with zero cloud dependencies, zero external internet requests, and zero client app installations.

---

## ⚡ Transfer Engines & Performance Benchmarks

Choose the optimal transport mode right from **Send Files**:

| Transfer Mode | Path | Extra Sender Disk | Server Disk Used | Receiver Browser RAM | Best For |
|---|---|---|---|---|---|
| **Turbo to Host PC** *(Fastest TCP)* | Device → Target Host PC (`6x` parallel 8 MB TCP streams + `os.pwrite`) | **0 bytes** | Final file only | **0 bytes** | **Mobile / Laptop → Host PC** (10 GB+ files at full NIC/Wi-Fi speed; supports any discovered LAN Host PC) |
| **Live TCP Pipe** *(Universal Peer-to-Peer)* | Device A → Host ~16 MB RAM Ring → Device B native download | **0 bytes** | **0 bytes** | **0 bytes** | **Any Device A → Any Device B** (works on iOS Safari, Android, Firefox, Chrome, Windows, macOS, Linux — 10 GB+ safe) |
| **WebRTC Direct P2P** | Device A ↔ Device B (DTLS DataChannel, 8 MB read-ahead, 4 MB disk-write batching) | **0 bytes** | **0 bytes** | ~16 MB (Chrome/Edge) | Pure direct peer-to-peer bypassing the host radio completely |
| **Multi-Worker Share (PIN / Link / QR)** | Resumable parallel chunked vault (`2–8x` streams, Web Worker AES-GCM 256) | **0 bytes** | Share size | ~16 MB (disk-streaming E2EE) | Async sharing, 4-digit PINs, QR codes, passwords, expiry, self-destruct, and group/direct inbox |

**Verified Local Engine Benchmarks (Linux Host, Python 3.10 + `uvloop` + `httptools`):**
- **Turbo Direct-to-Host TCP (128 MB, 6 streams, `os.pwrite`):** `457.4 MB/s` (`3,659 Mbps`)
- **Zero-Disk Live TCP Pipe (48 MB, 4 push streams → RAM ring → pull stream):** `307.3 MB/s` (`2,458 Mbps`)

---

## 📸 Screenshots

| Send Files — Turbo TCP, Share Link & Direct P2P | Nearby Radar, Saved Friends & LAN Chat |
|---|---|
| ![Send Files — Turbo Direct-to-Host TCP & P2P](docs/screenshots/send-turbo.png) | ![Nearby Network Radar, Friends & LAN Chat](docs/screenshots/nearby-radar.png) |

| Receive Files — 4-Digit PIN Keypad & Zero-Knowledge E2EE | Network Shared Clipboard |
|---|---|
| ![Receive Files — 4-Digit PIN Keypad](docs/screenshots/receive-pin.png) | ![Network Shared Clipboard](docs/screenshots/shared-clipboard.png) |

---

## 🔥 Key Features (v2.5)

### 1. 5-Layer Nearby Host & Device Detection
Works reliably even on corporate Wi-Fi routers with IGMP snooping or multicast/broadcast filtering:
1. **Live Mesh Presence (`/ws` + `/api/discovery/online`)**: Every phone, tablet, and laptop with SecureDrop open appears instantaneously with OS/browser detection and 1-click **Send P2P**, **Private Chat**, **Add Friend**, and **Push Clipboard**.
2. **Per-Interface UDP Multicast (`239.255.45.67:45678`)**: Explicitly binds `IP_MULTICAST_IF` across all physical IPv4 interfaces (filtering Docker/libvirt virtual bridges).
3. **Exact-CIDR Subnet Broadcasts**: Uses real interface prefix lengths (`ip -4 -o addr show` + cross-platform fallback).
4. **Pure-Python mDNS / Bonjour (`224.0.0.251:5353`)**: Zero-dependency `_securedrop._tcp.local` PTR/SRV/TXT/A announcer and listener for macOS, iOS, Linux, and Windows.
5. **Active Parallel Subnet Scanner (`POST /api/discovery/scan` + `/api/discovery/announce`)**: On-demand **Deep LAN Scan** sweeps the local RFC1918 `/24` subnet in parallel for bidirectional host discovery.

### 2. Permanent Friends & Floating Windows-Style Notifications
- **Permanent Friends & Contacts**: Send friend requests from any nearby device card or by username (`POST /api/friends/request`). Accepted contacts stay permanently in **Saved Friends & Contacts** with live Online/Offline status and 1-click P2P or DM Chat.
- **Floating Notification Stack**: Bottom-right Windows-style floating pop-ups across all tabs for incoming Direct Messages (with inline **Open Chat & Reply**), LAN chat messages, and Friend Requests (with inline **Accept / Decline**).
- **Native OS Desktop Alerts**: Optional browser `Notification` API pop-ups when the tab is minimized or backgrounded.

### 3. Mastery Security & True Zero-Knowledge E2EE
- **True Zero-Knowledge Browser E2EE**: AES-GCM 256 keys are generated in the browser, encrypted/decrypted off-thread in a **Web Worker pool** (`src/workers/cryptoWorker.ts`), and kept strictly in URL `#key=...` fragments — **never persisted on the server** and never leaked via `/api/shares/by-pin/{pin}` or query logs.
- **HMAC-Signed `HttpOnly` Guest Cookies**: Persistent goofy guest profiles (e.g. `VelvetOtter_314`) are cryptographically signed with a server HMAC-SHA256 secret to prevent session spoofing.
- **Strict Tenant & Route Isolation**:
  - `read_chunk_bytes` enforces `share_token` + `file_id` + `chunk_index` ownership.
  - Locked share manifests, chunk statuses, and integrity checks require valid access tickets or ownership.
  - Private `dm_*` chat channels enforce two-participant authorization and scoped WebSocket delivery.
  - Rate limiting (`auth_limiter`, `pin_limiter`, `tcp_limiter`) protects login, registration, share unlock, PIN lookup, pairing verification, and TCP `:9001`.
  - Strict `Content-Security-Policy`, `Permissions-Policy`, `X-Content-Type-Options`, `X-Frame-Options`, and `Referrer-Policy` headers.
- **Built-In Local LAN HTTPS / Root CA (`--tls`)**: Zero-dependency `cryptography` certificate generator (`securedrop/tls.py`) creates a persistent Local Root CA (`GET /api/tls/ca.crt`) and multi-SAN server certificate covering all LAN IPs so WebCrypto & Clipboard APIs work on every mobile and remote browser.

### 4. Collaboration, Media & Enterprise Admin
- **Live Collaborative Drop-Boxes (`/rooms`)**: Multi-peer rooms with parallel multi-file drops and optional room PINs.
- **Shared Network Clipboard (`/clipboard`)**: Real-time `Ctrl+V` paste-to-share with Public LAN, Group, and Direct User scopes.
- **RFC 7233 Media Gallery (`/gallery`)**: Byte-range video streaming, image slideshow lightbox, and continuous auto-advancing audio playlist.
- **Streaming Watch-Folder (`securedrop/watch/`)**: Constant-RAM 4 MB chunk ingestion with AES-GCM encryption, QR generation, and auto-archiving.
- **Admin Cockpit (`/admin`)**: Real-time vault/disk telemetry, pending download approval controls, and 4 paginated modals (Storage Audit, User RBAC, Background TCP Pulls, Security Audit Logs).
- **100% Air-Gapped PWA**: Zero external font/CDN requests, local SVG favicon, `manifest.json` with Web Share Target, and single shared WebSocket bus with exponential-backoff reconnect.

---

## 🏗️ Architecture

```text
                 +-------------------------------------------------------+
                 |               Air-Gapped Local Network (LAN)          |
                 +-------------------------------------------------------+
                                             |
          +----------------------------------+----------------------------------+
          |                                  |                                  |
 [Host SecureDrop Node]             [Mobile / Peer A]                  [Laptop / Peer B]
 +-------------------------------+  +-------------------------+        +-------------------------+
 | FastAPI + uvloop (TCP :8000)  |<-| React 18 + Vite PWA     |<-P2P-->| React 18 + Vite PWA     |
 | - Turbo TCP os.pwrite Engine  |  | - Turbo 6x TCP Upload   | WebRTC | - Direct-to-Disk Save   |
 | - Zero-Disk Live TCP Pipe     |  | - Live Zero-Disk Pipe   |  OR    | - Native OS Download    |
 | - Web Worker E2EE Vault       |  | - Web Worker AES-GCM    |<-Pipe->| - Floating Chat Alerts  |
 | - Shared WS Presence & Signal |  | - Friends & DM Chat     |  TCP   | - 4-Digit Keyboard PIN  |
 | - Watch-Folder Stream Daemon  |  +-------------------------+        +-------------------------+
 |                               |
 | TCP Chunk Server (TCP :9001)  |  <-- Keep-alive pipelined chunk pulls
 | 5-Layer Discovery Engine      |  <-- Multicast 239.255.45.67:45678 + mDNS :5353 + Subnet Scan
 | Storage Engine (SQLite WAL)   |  <-- Aggregated queries, HMAC sessions, RBAC quotas
 +-------------------------------+
```

---

## 🔐 Roles & Storage Quotas (RBAC)

| Role | Share Vault Quota | Direct P2P & Live TCP Pipe | Capabilities |
|---|---|---|---|
| **Admin** | Unlimited | Unlimited (0 server disk) | Full telemetry, RBAC governance, storage scrubbing, access approvals, audit logs |
| **Member** | 50 GB | Unlimited (0 server disk) | Parallel chunked uploads, Groups, Direct Shares Inbox, Friends, Live Rooms |
| **Guest** | 2 GB | Unlimited (0 server disk) | HMAC-signed persistent guest identity, PIN/QR receive, Live Rooms, Friends, P2P & Live Pipe |

---

## 🚀 Quick Start

### 1. Install & Build

```bash
git clone git@github.com:nexus8222/SecureDrop.git
cd SecureDrop

# Install Python backend dependencies
python3 -m pip install -r requirements.txt

# Build React + TypeScript + Web Worker frontend bundle
cd frontend && npm install && npm run build && cd ..
```

### 2. Run the Server

```bash
# Standard HTTP mode (background daemon via start.sh)
./start.sh

# Or run in foreground
./start.sh --foreground

# Optional: Enable automatic Local LAN HTTPS/TLS (unlocks WebCrypto E2EE on all LAN IPs)
python3 run.py --tls
# Then download & trust the local Root CA on client devices from:
# https://<HOST-LAN-IP>:8000/api/tls/ca.crt
```

**Service Management:**
```bash
./start.sh status   # Process health, CPU/RAM, URLs
./start.sh logs     # Follow live logs
./start.sh restart  # Clean restart
./start.sh stop     # Graceful shutdown
```

### 3. Maximizing Wi-Fi & 10 GB+ Transfer Speed
- **Mobile → Host PC**: Use **Send Files → Turbo to Host PC (Fastest)** (`6` streams, `8 MB` chunks). Files save directly to `securedrop/storage/pulls/direct_drops/`.
- **Device A → Device B (any OS/browser)**: Use **Send Files → Direct P2P → Live TCP Pipe (Fastest)** for zero server disk and zero receiver browser RAM.
- **Linux Wi-Fi Tip**: If your laptop uses Wi-Fi power saving (`iwconfig` shows `Power Management:on`), disable it for maximum wireless throughput:
  ```bash
  sudo iw dev <your-wifi-iface> set power_save off
  ```
- **Ethernet Tip**: Connecting even one device via Ethernet eliminates Wi-Fi half-duplex contention and typically doubles wireless transfer speeds.

---

## 🔌 Key API Endpoints

### High-Speed Streaming & Transfers
- `POST /api/turbo/init`, `PUT /api/turbo/{id}/chunk/{idx}`, `POST /api/turbo/{id}/complete` — Parallel Kernel-TCP direct-to-host `os.pwrite` engine.
- `POST /api/pipe/create`, `PUT /api/pipe/{id}/chunk/{idx}`, `GET /api/pipe/{id}/pull`, `POST /api/pipe/{id}/reject` — Zero-disk bounded RAM-ring live TCP pipe between any two devices.
- `POST /api/shares`, `POST /api/shares/{token}/files`, `PUT /api/shares/{token}/files/{fid}/chunks/{idx}` — Resumable chunked share vault.
- `GET /api/shares/{token}/files/{fid}/stream`, `GET /api/shares/{token}/zip`, `GET /api/gallery` — Byte-range streaming, ZIP64 streaming, and Media Gallery.

### Discovery, Friends & Real-Time Collaboration
- `GET /api/discovery/online`, `GET /api/discovery/peers`, `GET /api/discovery/interfaces` — Live presence & multi-protocol LAN nodes.
- `POST /api/discovery/probe`, `POST /api/discovery/scan`, `POST /api/discovery/announce` — Multicast/mDNS probe and active `/24` subnet scan.
- `GET /api/friends`, `POST /api/friends/request`, `POST /api/friends/{id}/respond`, `DELETE /api/friends/{user_id}` — Permanent friends & contacts.
- `GET/POST /api/rooms`, `GET/POST /api/chat/{channel}`, `GET/POST /api/clipboard`, `POST /api/clipboard/push` — Live Drop-Boxes, participant-locked DMs, and Shared Clipboard.
- `GET /api/tls/ca.crt` — Download local LAN Root CA certificate.

---

## 📄 License

Licensed under the MIT License.
