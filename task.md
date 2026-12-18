# SecureDrop LAN Enterprise — Task Roadmap

## Active & Upcoming Engineering Tasks

### 1. [COMPLETED] Network Clipboard Sharing & Interactive Paste Target Prompt
- [x] Audit existing `ClipboardTerminal.tsx` and backend `/api/clipboard*` endpoints.
- [x] Extend `clipboard_items` schema with `owner_user_id`, `sender_name`, `share_mode` (`public`, `group`, `direct`), `group_id`, `target_usernames_json`, `share_token`, `pin`.
- [x] Add `GET /api/clipboard` endpoint returning public LAN, user's group, user's direct, and self-owned clipboard items.
- [x] Enforce authentication/authorization so only logged-in users can share to `group` or `direct` targets; guests restricted to `public`.
- [x] Emit targeted WebSocket events (`clipboard_shared`, `clipboard_deleted`) so connected LAN clients update live.
- [x] Build interactive **Paste Share Prompt** in `ClipboardTerminal.tsx` triggered on `Ctrl+V` / paste or "+ Share Clipboard":
  - Ask user who to share with: **Public (LAN Network)**, **Group** (logged-in only), **Direct Users** (logged-in only, multi-select).
  - Include inline Group Creation & Member Management so logged-in users can create/populate groups on the spot.
- [x] Fix related flaws in `DirectSharesTerminal.tsx`, `ReceiveTerminal.tsx`, `RadarChatTerminal.tsx`, `HostedSharesTerminal.tsx`, and `securedrop/main.py`.

---

### 2. [HIGH PRIORITY] Increase File Sharing Speed to Super-Fast (Optimize Chunking Pipeline)
Current bottleneck analysis:
- `SendTerminal.tsx` uploads chunks **strictly sequentially** (`for (let cIdx = 0; cIdx < chunkCount; cIdx++)`), wasting multi-core CPU and full-duplex LAN bandwidth.
- Fixed `4 MB` chunks create excessive HTTP request/SQLite transaction overhead on multi-gigabyte transfers.
- Each chunk performs synchronous SQLite count queries and blocking file writes inside the async request path.

Optimization Plan:
- [ ] **Concurrent Worker Pool Upload (`SendTerminal.tsx`):** Replace sequential chunk loop with a concurrent `Promise` worker pool (4-6 parallel chunk uploads in flight with per-chunk retry).
- [ ] **Adaptive Dynamic Chunk Sizing:** Scale chunk size dynamically by payload size (e.g., `4 MB` for <100 MB, `16 MB` for 100 MB–2 GB, `32 MB` for >2 GB) to slash HTTP round-trips by 4x-8x.
- [ ] **Single-Shot Fast Path:** Upload small files (<16 MB) in a single combined request without multi-round chunk negotiation overhead.
- [ ] **Non-Blocking Async Disk I/O (`securedrop/main.py`):** Offload disk writes (`path.write_bytes`), AES-GCM encryption, and hashing via `asyncio.to_thread` so FastAPI event loop never stalls across concurrent uploads.
- [ ] **Batch / Lightweight DB Metadata Updates:** Eliminate redundant `SELECT COUNT(*)` per chunk and optimize chunk DB insertion throughput.
- [ ] **High-Speed Parallel Download / Stream Tuning:** Increase streaming read chunk buffer size (256 KB -> 1 MB) and support pre-fetching next chunk in `stream_file` / `stream_zip`.
