# SecureDrop LAN — Native Kotlin Android & Android TV App (v3.2 Apex)

A dedicated, zero-bloat native Kotlin + Jetpack Compose application engineered for:
- **Android 9.0 (API 28) through Android 17 (API 37)**
- **Android Phones, Tablets & Android TV** (full Leanback launcher, TV banner, 10-foot Left Navigation Rail, bright D-Pad focus rings, TV Kiosk QR, and Remote Keyboard)
- **1.5 GB RAM Low-Memory Devices** (e.g., Android 9 TV boxes with 128–192 MB Java heap caps)

## New in v3.2 Apex
- **Embedded Serverless Micro-Host (`EmbeddedLanHost.kt` + `HostForegroundService.kt`)**: Direct **Phone ↔ TV** and **Phone ↔ Phone** transfers with **no PC running**, plus a built-in HTML5 Drop & TV Remote Web Portal on `GET /`!
- **TV Receive Kiosk & Scannable QR (`TvHubScreen.kt`, `QrTools.kt`)**: Giant QR code + 4-digit pairing PIN + live incoming file ticker + 1-tap APK install or playback.
- **Phone → TV Remote Keyboard & Cast**: Send clipboard text, URLs, Cast Media streams, Play/Pause, Next/Prev, Volume+/−, and Mute straight to Android TV over LAN.
- **Direct Media Streaming (0 MB Storage)**: Stream `.mp4`/`.mkv`/audio from Direct Drops or Media Gallery directly into VLC/Kodi/MX/TV Player via HTTP `Range` without downloading first.
- **1-Click Remote APK Sideloader (`MediaAndApkHelper.kt`)**: Install received `.apk` files directly on Phone or Android TV via `FileProvider`.
- **Auto-Resume Parallel Downloads (`.sdpart` + `.meta`)**: Interrupted downloads resume from exact missing byte ranges instead of restarting from 0%.
- **Biometric / TV Remote PIN App Lock & Panic Wipe (`AppLockManager.kt`)**: Native Android 9+ `BiometricPrompt` + D-Pad PIN Pad backed by salted PBKDF2-SHA256 inside `AndroidKeyStore`, plus 1-tap Panic Wipe zeroizing the keystore & vault.
- **Wi-Fi Background Auto-Sync Folder (`AutoSyncJobService.kt`)**: Native `JobScheduler` Wi-Fi-only (+ optional charging-only) delta backup to PC Sync Folders.
- **Auto-Burn Received Files Cleaner**: Configurable 24h / 3d / 7d automatic cleanup for low-storage TV boxes.
- **In-App Local Downloads Manager & Speed Benchmarks (`DownloadsScreen.kt`)**, **Quick Settings Tile**, **Home Screen Widget**, **Notification Quick-Actions**, and **Camera QR Scanner** (Hosts, `#key=` Shares, TV Kiosk, and 5 GHz Wi-Fi QRs).

## 1.5 GB RAM & Zero-Copy Streaming Engineering
- **Adaptive Hardware Profile (`DeviceProfile.kt`)**: automatically detects `ActivityManager.isLowRamDevice`, total RAM (`<= 2.1 GB`), and Java heap limit (`<= 192 MB`), capping concurrent workers (`3x` vs `6x`) and chunk sizes (`2 MB` vs `8 MB`).
- **Zero-Copy Streaming Uploads (`TransferEngine.kt`)**: pumps slices directly from `ContentResolver.openFileDescriptor` → `FileChannel` in **64 KB buffers** straight into OkHttp's TCP socket — never allocating whole files in RAM.
- **Direct-to-Disk Parallel Downloads**: 3x/6x concurrent HTTP `Range` requests and LAN Swarm downloads write directly at exact file offsets using `RandomAccessFile` / `FileChannel.write(ByteBuffer, pos)` — **10 GB+ files download in < 10 MB RAM**.
- **Foreground Transfer Service (`TransferForegroundService.kt`)**: API 28–37 `dataSync` foreground service holding CPU + Low-Latency Wi-Fi locks so massive transfers never drop when the screen turns off.

## Security & Full v3.1 Feature Parity
- **Hardware Keystore Vault (`VaultStore.kt`)**: `AndroidKeyStore` AES-256-GCM encryption at rest for HMAC session cookies, Zero-Knowledge E2EE keys, pinned Ed25519 host fingerprints, and pinned LAN TLS Root CAs.
- **Ed25519 TOFU Host Pinning + MITM Warning** & **Local LAN Root CA (`/api/tls/ca.crt`) TLS Pinning**.
- **Wire-Compatible Cryptography (`SecureCrypto.kt`)**:
  - Zero-Knowledge File Share AES-256-GCM (`#key=` never sent to server)
  - DM E2EE (`e2ee:<salt>.<iv>.<ct>` PBKDF2-SHA256 60,000 iters + AES-256-GCM, interoperable with SecureDrop Web)
  - Quick CAS Deduplication Fingerprint (identical SHA-256 head/tail formula as Web for instant 0.1s dedup hits)
- **4-Layer LAN Discovery**: UDP Multicast (`239.255.45.67:45678` + safe `MulticastLock`), Subnet Broadcast, Android NSD mDNS (`_securedrop._tcp.`), and bounded RFC1918 `/24` HTTP scanner.
- **Android Share Sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`)**: share photos, videos, documents, or text directly from any Android app into SecureDrop.
- **Full v3.0 / v3.1 Feature Suite**: Auto-Pilot, Resumable Turbo v3 (`.trb.state`), CAS Dedup, Gzip Auto-Compress, QoS Speed Cap, Folder Tree Upload, Live Zero-Disk TCP Pipe (Send & Accept Direct to Disk), Share Vault (PIN / `#key=` / Password / Self-Destruct), Collaborative Rooms, Media Gallery (1-tap Open in Phone/TV Player), Global Chat & E2EE 1-to-1 DMs, Permanent Friends & Floating Alerts, Shared Text & Screenshot Clipboard, Inline File Preview, Archive Explorer (`.zip`/`.tar`), Merkle Root Proofs, 1-to-Many LAN Swarms, RAM-Only Burn-After-Read Vault, PAKE Wormhole, Delta-Sync Folders, Continuity Camera, Find-My-Device Chime, and Admin 5 GHz Hotspot Control.

## Build & Install (Phone & Android TV)
```bash
cd android
# Build Debug APK
./gradlew assembleDebug

# Build Minified Release APK (R8 shrunk — smallest footprint for 1.5 GB RAM TVs)
./gradlew assembleRelease

# Run JVM Crypto & Security Unit Tests
./gradlew testDebugUnitTest

# Sideload directly onto an Android Phone or Android TV over USB or Wi-Fi ADB:
adb connect <TV_OR_PHONE_IP>:5555
adb install -r app/build/outputs/apk/release/app-release.apk
```
