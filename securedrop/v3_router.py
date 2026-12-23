"""SecureDrop LAN v3.0 — Apex Modular FastAPI Router.

Implements:
- Resumable Turbo TCP v3 with persistent `.trb.state` chunk bitmaps & LZ4/E2EE support
- RAM-Only Ephemeral Vault (zero-SSD drops with auto-scrub-on-read)
- 1-to-Many LAN Swarm engine (peer-assisted chunk fan-out)
- Delta Sync & Content-Defined Chunk Diffing + Live Sync Folders
- Remote Archive Explorer (.zip / .tar / .tar.gz listing & single-file extraction, Zip-Slip safe)
- Wi-Fi Direct / SoftAP Hotspot Boost (nmcli + Wi-Fi QR) & live link bottleneck analyzer
- Ed25519 Node Identity, Challenge Signing & TOFU Peer Key Pinning
- PAKE Word-Phrase Wormhole Rendezvous (`42-cobalt-otter`)
- E2EE Clipboard Image / Screenshot Sync
- Live v3.0 Telemetry & Crypto Capabilities
"""
from __future__ import annotations

import asyncio
import hashlib
import io
import json
import math
import mimetypes
import os
import re
import secrets
import shutil
import subprocess
import tarfile
import threading
import time
import zipfile
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

import qrcode
from fastapi import APIRouter, HTTPException, Query, Request, Response
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel, Field

from securedrop.crypto_v3 import (
    NodeIdentity,
    adaptive_compress,
    adaptive_decompress,
    b64url_decode,
    b64url_encode,
    compute_file_merkle,
    compute_merkle_root,
    crypto_capabilities,
    fast_hash_bytes,
    generate_wormhole_code,
    should_compress_filename,
)


# ---------------------------------------------------------------------------
# Pydantic Models
# ---------------------------------------------------------------------------

class TurboV3Init(BaseModel):
    filename: str
    size: int
    chunk_size: int = 8 * 1024 * 1024
    fingerprint: Optional[str] = None
    mime: Optional[str] = "application/octet-stream"
    compress: bool = False
    e2ee: bool = False


class RamDropCreate(BaseModel):
    title: str = "RAM Ephemeral Drop"
    filename: Optional[str] = None
    text: Optional[str] = None
    ttl_seconds: int = 600
    burn_after_read: bool = True
    max_reads: int = 1


class SwarmCreate(BaseModel):
    source_kind: str = "direct_drop"  # "direct_drop" or "share"
    filename: Optional[str] = None
    share_token: Optional[str] = None
    file_id: Optional[str] = None
    chunk_size: int = 4 * 1024 * 1024


class SwarmJoin(BaseModel):
    peer_id: str
    peer_name: str = "LAN Peer"
    peer_url: Optional[str] = None


class SwarmHave(BaseModel):
    peer_id: str
    chunk_indices: List[int] = Field(default_factory=list)


class DeltaDiffRequest(BaseModel):
    target_filename: str
    chunk_size: int = 4 * 1024 * 1024
    chunk_hashes: List[str] = Field(default_factory=list)


class SyncFolderCreate(BaseModel):
    name: str
    description: Optional[str] = ""


class SyncManifestRequest(BaseModel):
    # relative_path -> {size, mtime, hash}
    files: Dict[str, Dict[str, Any]] = Field(default_factory=dict)


class PeerKeyPin(BaseModel):
    device_id: str
    public_key_b64: str
    label: Optional[str] = None


class WormholeCreate(BaseModel):
    sender_pubkey: str
    metadata: Dict[str, Any] = Field(default_factory=dict)
    ttl_seconds: int = 600


class WormholeClaim(BaseModel):
    code: str
    receiver_pubkey: str


class HotspotEnable(BaseModel):
    ssid: Optional[str] = None
    password: Optional[str] = None
    band: str = "a"  # 'a' = 5 GHz, 'bg' = 2.4 GHz


class ClipboardImageCreate(BaseModel):
    filename: str = "screenshot.png"
    mime: str = "image/png"
    data_b64: str
    ttl_seconds: int = 3600


class CasCheckRequest(BaseModel):
    cas_id: str
    filename: str
    size: int


class CasRegisterRequest(BaseModel):
    cas_id: str
    filename: str
    size: int


def _sanitize_name(name: str) -> str:
    clean = Path((name or "file.bin").replace("\\", "/")).name.strip()
    clean = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", clean)
    return clean[:180] or f"drop_{int(time.time())}.bin"


def _sanitize_rel_path(rel: str) -> str:
    parts = [p for p in (rel or "").replace("\\", "/").split("/") if p and p not in (".", "..")]
    if not parts:
        raise HTTPException(400, "Invalid relative path")
    return "/".join(parts)


def _safe_child(base: Path, rel: str) -> Path:
    base_resolved = base.resolve()
    clean_rel = _sanitize_rel_path(rel)
    target = (base_resolved / clean_rel).resolve()
    try:
        target.relative_to(base_resolved)
    except ValueError:
        raise HTTPException(400, "Path escapes allowed directory")
    return target


def _parse_range(header: str, size: int) -> Optional[Tuple[int, int]]:
    if not header or not header.startswith("bytes="):
        return None
    try:
        s, e = header[6:].split("-", 1)
        s, e = s.strip(), e.strip()
        if s and e:
            start, end = int(s), int(e)
        elif s:
            start, end = int(s), size - 1
        elif e:
            start, end = max(0, size - int(e)), size - 1
        else:
            return None
        if start < 0 or start > end or start >= size:
            return None
        return start, min(end, size - 1)
    except Exception:
        return None


def _detect_wifi_status() -> Dict[str, Any]:
    """Query local Wi-Fi link speed, band, power-save state, and Ethernet presence."""
    info: Dict[str, Any] = {
        "wifi_iface": None,
        "ssid": None,
        "frequency_ghz": None,
        "link_mbps": None,
        "power_save": None,
        "has_ethernet": False,
        "hotspot_active": False,
        "hotspot_ssid": None,
        "recommended_streams": 6,
        "recommended_chunk_mb": 8,
        "hint": "Using balanced multi-stream Kernel TCP settings.",
    }
    try:
        nm_out = subprocess.check_output(
            ["nmcli", "-t", "-f", "DEVICE,TYPE,STATE,CONNECTION", "dev"],
            stderr=subprocess.DEVNULL,
            timeout=2,
        ).decode()
        for line in nm_out.splitlines():
            parts = line.split(":")
            if len(parts) < 4:
                continue
            dev, dtype, state, conn = parts[0], parts[1], parts[2], parts[3]
            if dtype == "ethernet" and state == "connected":
                info["has_ethernet"] = True
            if dtype == "wifi" and state == "connected":
                info["wifi_iface"] = dev
                if "hotspot" in conn.lower():
                    info["hotspot_active"] = True
                    info["hotspot_ssid"] = conn
    except Exception:
        pass

    iface = info["wifi_iface"]
    if iface:
        try:
            iw_out = subprocess.check_output(["iwconfig", iface], stderr=subprocess.DEVNULL, timeout=2).decode()
            m_ssid = re.search(r'ESSID:"([^"]*)"', iw_out)
            if m_ssid:
                info["ssid"] = m_ssid.group(1)
            m_freq = re.search(r"Frequency:([\d.]+)\s*GHz", iw_out)
            if m_freq:
                info["frequency_ghz"] = float(m_freq.group(1))
            m_rate = re.search(r"Bit Rate[=:]([\d.]+)\s*Mb/s", iw_out)
            if m_rate:
                info["link_mbps"] = float(m_rate.group(1))
            m_ps = re.search(r"Power Management:(on|off)", iw_out, re.IGNORECASE)
            if m_ps:
                info["power_save"] = m_ps.group(1).lower() == "on"
        except Exception:
            pass

    if info["has_ethernet"]:
        info["recommended_streams"] = 8
        info["recommended_chunk_mb"] = 16
        info["hint"] = "Wired Ethernet active — optimal full-duplex line speed (use 8 streams / 16 MB chunks)."
    elif info["power_save"]:
        info["recommended_streams"] = 6
        info["recommended_chunk_mb"] = 8
        info["hint"] = (
            f"Wi-Fi power save is ON on {info['wifi_iface']}. Run "
            f"`sudo iw dev {info['wifi_iface']} set power_save off` to cut micro-sleep latency."
        )
    elif info["frequency_ghz"] and info["frequency_ghz"] < 3.0:
        info["recommended_streams"] = 4
        info["recommended_chunk_mb"] = 4
        info["hint"] = "Connected on 2.4 GHz Wi-Fi. Switch to 5/6 GHz or Hotspot Boost for 3–6x faster transfers."
    elif info["link_mbps"]:
        info["hint"] = (
            f"Connected on {info['frequency_ghz'] or 5} GHz Wi-Fi ({info['link_mbps']:.0f} Mbps link). "
            "If both devices use Wi-Fi, connect one to Ethernet or Hotspot Boost to eliminate half-duplex overhead."
        )
    return info


def build_v3_router(
    *,
    db: Any,
    direct_drops_dir: Path,
    storage_dir: Path,
    chunk_dir: Path,
    keys_dir: Path,
    resolve_actor: Callable[[Request], Tuple[str, str, bool, Optional[Dict[str, Any]]]],
    is_admin_request: Callable[[Request], bool],
    require_admin: Callable[[Request], None],
    broadcast_coro: Callable[..., Any],
    get_local_ips: Callable[[], List[str]],
    web_port_getter: Callable[[], int],
    version: str = "3.0.0",
) -> APIRouter:
    router = APIRouter(prefix="/api/v3", tags=["v3-apex"])
    sync_root = storage_dir / "sync_folders"
    sync_root.mkdir(parents=True, exist_ok=True)
    direct_drops_dir.mkdir(parents=True, exist_ok=True)
    node_identity = NodeIdentity(keys_dir)

    # Extra v3 SQLite tables (idempotent)
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS peer_keys(
            device_id TEXT PRIMARY KEY,
            public_key_b64 TEXT NOT NULL,
            fingerprint TEXT NOT NULL,
            label TEXT,
            pinned_at INTEGER NOT NULL,
            last_verified INTEGER NOT NULL
        )
        """
    )
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS sync_folders(
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            description TEXT,
            owner_id TEXT NOT NULL,
            created_at INTEGER NOT NULL
        )
        """
    )
    db.execute(
        """
        CREATE TABLE IF NOT EXISTS cas_index(
            cas_id TEXT PRIMARY KEY,
            filename TEXT NOT NULL,
            size INTEGER NOT NULL,
            created_at INTEGER NOT NULL
        )
        """
    )

    # In-memory bounded stores
    _lock = threading.Lock()
    _turbo_v3: Dict[str, Dict[str, Any]] = {}
    _ram_drops: Dict[str, Dict[str, Any]] = {}
    _ram_bytes_used = 0
    RAM_DROP_MAX_TOTAL = 512 * 1024 * 1024  # 512 MB cap for zero-SSD RAM drops

    _swarms: Dict[str, Dict[str, Any]] = {}
    _wormholes: Dict[str, Dict[str, Any]] = {}
    _clipboard_images: Dict[str, Dict[str, Any]] = {}
    _active_hotspot: Dict[str, Any] = {}

    def _now() -> int:
        return int(time.time())

    def _cleanup_expired_mem() -> None:
        nonlocal _ram_bytes_used
        t = _now()
        with _lock:
            for k in [k for k, v in _ram_drops.items() if v["expires_at"] < t]:
                item = _ram_drops.pop(k, None)
                if item:
                    _ram_bytes_used = max(0, _ram_bytes_used - len(item["data"]))
            for k in [k for k, v in _wormholes.items() if v["expires_at"] < t]:
                _wormholes.pop(k, None)
            for k in [k for k, v in _clipboard_images.items() if v["expires_at"] < t]:
                _clipboard_images.pop(k, None)

    def _state_path(part_path: Path) -> Path:
        return part_path.with_name(part_path.name + ".trb.state")

    def _load_resumable_from_disk(transfer_id: str) -> Optional[Dict[str, Any]]:
        for sp in direct_drops_dir.glob("*.trb.state"):
            try:
                st = json.loads(sp.read_text())
                if st.get("transfer_id") == transfer_id:
                    return st
            except Exception:
                continue
        return None

    def _save_state_file(sess: Dict[str, Any]) -> None:
        payload = {
            "transfer_id": sess["transfer_id"],
            "upload_token": sess["upload_token"],
            "owner_id": sess["owner_id"],
            "sender_name": sess["sender_name"],
            "filename": sess["filename"],
            "dest_path": str(sess["dest_path"]),
            "part_path": str(sess["part_path"]),
            "size": sess["size"],
            "chunk_size": sess["chunk_size"],
            "chunk_count": sess["chunk_count"],
            "fingerprint": sess.get("fingerprint"),
            "completed": sorted(sess["completed"]),
            "leaf_hashes": sess["leaf_hashes"],
            "compress": sess.get("compress", False),
            "e2ee": sess.get("e2ee", False),
            "updated_at": _now(),
        }
        tmp = sess["state_path"].with_suffix(".state.tmp")
        tmp.write_text(json.dumps(payload))
        tmp.replace(sess["state_path"])

    def _rehydrate_session(st: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        part_path = Path(st["part_path"])
        if not part_path.exists():
            return None
        fd = os.open(str(part_path), os.O_RDWR)
        sess = {
            **st,
            "dest_path": Path(st["dest_path"]),
            "part_path": part_path,
            "state_path": _state_path(part_path),
            "fd": fd,
            "completed": set(st.get("completed") or []),
            "leaf_hashes": dict(st.get("leaf_hashes") or {}),
            "started_at": time.monotonic(),
            "last_broadcast": 0.0,
            "closed": False,
        }
        sess["received_bytes"] = sum(
            min(sess["chunk_size"], max(0, sess["size"] - idx * sess["chunk_size"]))
            for idx in sess["completed"]
        )
        return sess

    # -----------------------------------------------------------------------
    # 1. Telemetry & Crypto Capabilities
    # -----------------------------------------------------------------------

    @router.get("/telemetry")
    async def v3_telemetry() -> Dict[str, Any]:
        _cleanup_expired_mem()
        resumable = list(direct_drops_dir.glob("*.trb.state"))
        drops = [p for p in direct_drops_dir.iterdir() if p.is_file() and not p.name.endswith((".part", ".trb.state", ".state.tmp"))]
        return {
            "version": version,
            "crypto": crypto_capabilities(),
            "node_fingerprint": node_identity.fingerprint(),
            "resumable_sessions": len(resumable),
            "direct_drops_count": len(drops),
            "ram_drops_active": len(_ram_drops),
            "ram_bytes_used": _ram_bytes_used,
            "ram_bytes_limit": RAM_DROP_MAX_TOTAL,
            "active_swarms": len(_swarms),
            "active_wormholes": len(_wormholes),
            "clipboard_images": len(_clipboard_images),
            "network": await asyncio.to_thread(_detect_wifi_status),
        }

    # -----------------------------------------------------------------------
    # 2. Persistent Resumable Turbo TCP v3 (.trb.state bitmap + LZ4 + Merkle)
    # -----------------------------------------------------------------------

    @router.post("/turbo/resume")
    async def turbo_v3_init_or_resume(data: TurboV3Init, request: Request) -> Dict[str, Any]:
        actor_id, sender_name, _, _ = resolve_actor(request)
        if data.size < 0:
            raise HTTPException(400, "Invalid file size")
        chunk_size = max(256 * 1024, min(32 * 1024 * 1024, int(data.chunk_size)))
        chunk_count = math.ceil(data.size / chunk_size) if data.size > 0 else 1

        # Match existing resumable transfer by fingerprint (survives reloads & Wi-Fi drops!)
        if data.fingerprint:
            for sp in direct_drops_dir.glob("*.trb.state"):
                try:
                    st = json.loads(sp.read_text())
                except Exception:
                    continue
                if st.get("fingerprint") == data.fingerprint and int(st.get("size", -1)) == data.size and Path(st["part_path"]).exists():
                    tid = st["transfer_id"]
                    with _lock:
                        sess = _turbo_v3.get(tid)
                        if not sess or sess["closed"]:
                            sess = _rehydrate_session(st)
                            if sess:
                                _turbo_v3[tid] = sess
                    if sess:
                        completed = sorted(sess["completed"])
                        comp_set = set(completed)
                        missing = [i for i in range(sess["chunk_count"]) if i not in comp_set]
                        return {
                            "ok": True,
                            "resumed": True,
                            "transfer_id": tid,
                            "upload_token": sess["upload_token"],
                            "filename": sess["filename"],
                            "chunk_size": sess["chunk_size"],
                            "chunk_count": sess["chunk_count"],
                            "completed_chunks": completed,
                            "missing_chunks": missing,
                            "bytes_done": sess["received_bytes"],
                        }

        disk = await asyncio.to_thread(shutil.disk_usage, direct_drops_dir)
        if data.size > disk.free - 256 * 1024 * 1024:
            raise HTTPException(413, f"Insufficient host disk space ({disk.free // (1024*1024)} MB free)")

        safe_name = _sanitize_name(data.filename)
        dest_path = _safe_child(direct_drops_dir, safe_name)
        if dest_path.exists():
            dest_path = _safe_child(direct_drops_dir, f"{dest_path.stem}_{_now()}{dest_path.suffix}")
        part_path = dest_path.with_name(dest_path.name + ".part")
        state_path = _state_path(part_path)

        def _alloc() -> int:
            fd = os.open(str(part_path), os.O_CREAT | os.O_RDWR | os.O_TRUNC, 0o644)
            if data.size > 0:
                try:
                    os.posix_fallocate(fd, 0, data.size)
                except Exception:
                    os.ftruncate(fd, data.size)
            return fd

        fd = await asyncio.to_thread(_alloc)
        tid = "trb3_" + b64url_encode(secrets.token_bytes(10))
        utok = "tupl3_" + b64url_encode(secrets.token_bytes(20))

        sess = {
            "transfer_id": tid,
            "upload_token": utok,
            "owner_id": actor_id,
            "sender_name": sender_name,
            "filename": dest_path.name,
            "dest_path": dest_path,
            "part_path": part_path,
            "state_path": state_path,
            "fd": fd,
            "size": data.size,
            "chunk_size": chunk_size,
            "chunk_count": chunk_count,
            "fingerprint": data.fingerprint,
            "compress": bool(data.compress and should_compress_filename(safe_name)),
            "e2ee": bool(data.e2ee),
            "completed": set(),
            "leaf_hashes": {},
            "received_bytes": 0,
            "started_at": time.monotonic(),
            "last_broadcast": 0.0,
            "closed": False,
        }
        with _lock:
            _turbo_v3[tid] = sess
            _save_state_file(sess)

        return {
            "ok": True,
            "resumed": False,
            "transfer_id": tid,
            "upload_token": utok,
            "filename": dest_path.name,
            "chunk_size": chunk_size,
            "chunk_count": chunk_count,
            "completed_chunks": [],
            "missing_chunks": list(range(chunk_count)),
            "bytes_done": 0,
            "auto_compress": sess["compress"],
        }

    @router.put("/turbo/{transfer_id}/chunk/{chunk_index}")
    async def turbo_v3_chunk(transfer_id: str, chunk_index: int, request: Request) -> Dict[str, Any]:
        tok = request.headers.get("x-upload-token") or ""
        with _lock:
            sess = _turbo_v3.get(transfer_id)
            if not sess:
                st = _load_resumable_from_disk(transfer_id)
                if st:
                    sess = _rehydrate_session(st)
                    if sess:
                        _turbo_v3[transfer_id] = sess
        if not sess or sess["closed"]:
            raise HTTPException(404, "Resumable turbo transfer not found")
        if not secrets.compare_digest(tok, sess["upload_token"]):
            raise HTTPException(403, "Invalid upload token")
        if chunk_index < 0 or chunk_index >= sess["chunk_count"]:
            raise HTTPException(400, "Chunk index out of bounds")

        offset = int(request.headers.get("x-chunk-offset") or (chunk_index * sess["chunk_size"]))
        if offset < 0 or offset > sess["size"]:
            raise HTTPException(400, "Chunk offset out of bounds")
        codec = (request.headers.get("x-compression") or "none").lower()

        raw = await request.body()
        if codec != "none":
            raw = await asyncio.to_thread(adaptive_decompress, raw, codec)

        leaf_hash = await asyncio.to_thread(fast_hash_bytes, b"\x00" + raw)
        await asyncio.to_thread(os.pwrite, sess["fd"], raw, offset)

        should_bcast = False
        now_mono = time.monotonic()
        with _lock:
            if chunk_index not in sess["completed"]:
                sess["completed"].add(chunk_index)
                sess["received_bytes"] += len(raw)
            sess["leaf_hashes"][str(chunk_index)] = leaf_hash
            _save_state_file(sess)
            rec = sess["received_bytes"]
            elapsed = max(now_mono - sess["started_at"], 0.001)
            speed = rec / elapsed
            if now_mono - sess["last_broadcast"] >= 0.35 or len(sess["completed"]) >= sess["chunk_count"]:
                sess["last_broadcast"] = now_mono
                should_bcast = True

        if should_bcast:
            await broadcast_coro(
                {
                    "type": "turbo_progress",
                    "transfer_id": transfer_id,
                    "filename": sess["filename"],
                    "sender_name": sess["sender_name"],
                    "bytes_done": rec,
                    "total_bytes": sess["size"],
                    "percent": min(100, round((rec / sess["size"]) * 100)) if sess["size"] else 100,
                    "speed_bps": speed,
                }
            )
        return {"ok": True, "chunk_index": chunk_index, "written": len(raw), "leaf_hash": leaf_hash}

    @router.post("/turbo/{transfer_id}/complete")
    async def turbo_v3_complete(transfer_id: str, request: Request) -> Dict[str, Any]:
        tok = request.headers.get("x-upload-token") or ""
        with _lock:
            sess = _turbo_v3.get(transfer_id)
            if not sess:
                st = _load_resumable_from_disk(transfer_id)
                if st:
                    sess = _rehydrate_session(st)
                    if sess:
                        _turbo_v3[transfer_id] = sess
        if not sess:
            raise HTTPException(404, "Transfer not found")
        if not secrets.compare_digest(tok, sess["upload_token"]):
            raise HTTPException(403, "Invalid upload token")

        missing = [i for i in range(sess["chunk_count"]) if i not in sess["completed"]]
        if missing:
            raise HTTPException(409, f"Transfer incomplete; {len(missing)} chunk(s) missing")

        ordered_leaves = [sess["leaf_hashes"].get(str(i), fast_hash_bytes(b"")) for i in range(sess["chunk_count"])]
        merkle_root = compute_merkle_root(ordered_leaves)

        with _lock:
            sess["closed"] = True
            _turbo_v3.pop(transfer_id, None)

        def _finalize() -> None:
            try:
                os.close(sess["fd"])
            except Exception:
                pass
            sess["part_path"].replace(sess["dest_path"])
            try:
                sess["state_path"].unlink(missing_ok=True)
            except Exception:
                pass

        await asyncio.to_thread(_finalize)
        elapsed = max(time.monotonic() - sess["started_at"], 0.001)
        avg_speed = sess["size"] / elapsed
        await broadcast_coro(
            {
                "type": "turbo_completed",
                "transfer_id": transfer_id,
                "filename": sess["filename"],
                "size": sess["size"],
                "sender_name": sess["sender_name"],
                "saved_path": str(sess["dest_path"]),
                "avg_speed_bps": avg_speed,
                "merkle_root": merkle_root,
            }
        )
        return {
            "ok": True,
            "filename": sess["filename"],
            "saved_path": str(sess["dest_path"]),
            "avg_speed_bps": avg_speed,
            "merkle_root": merkle_root,
        }

    @router.get("/turbo/sessions")
    async def turbo_v3_list_sessions() -> Dict[str, Any]:
        resumable = []
        for sp in direct_drops_dir.glob("*.trb.state"):
            try:
                st = json.loads(sp.read_text())
                resumable.append(
                    {
                        "transfer_id": st["transfer_id"],
                        "filename": st["filename"],
                        "size": st["size"],
                        "completed_count": len(st.get("completed") or []),
                        "chunk_count": st["chunk_count"],
                        "updated_at": st.get("updated_at", 0),
                    }
                )
            except Exception:
                continue

        files = []
        for p in sorted(direct_drops_dir.iterdir(), key=lambda x: x.stat().st_mtime if x.exists() else 0, reverse=True):
            if p.is_file() and not p.name.endswith((".part", ".trb.state", ".state.tmp")):
                st = p.stat()
                ext = p.suffix.lower()
                is_archive = ext in (".zip", ".tar", ".tgz") or p.name.lower().endswith((".tar.gz", ".tar.bz2", ".tar.xz"))
                files.append(
                    {
                        "filename": p.name,
                        "size": st.st_size,
                        "modified_at": int(st.st_mtime),
                        "is_archive": is_archive,
                        "mime": mimetypes.guess_type(p.name)[0] or "application/octet-stream",
                    }
                )
        return {"resumable": resumable, "files": files, "dir": str(direct_drops_dir)}

    @router.get("/turbo/download/{filename}")
    async def turbo_v3_download_file(filename: str, request: Request) -> Response:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists() or not path.is_file():
            raise HTTPException(404, "Direct drop file not found")
        file_size = path.stat().st_size
        mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        rng = _parse_range(request.headers.get("range") or "", file_size)
        if rng:
            start, end = rng
            length = end - start + 1

            async def _range_gen():
                with open(path, "rb") as fp:
                    fp.seek(start)
                    rem = length
                    while rem > 0:
                        data = fp.read(min(524288, rem))
                        if not data:
                            break
                        rem -= len(data)
                        yield data

            return StreamingResponse(
                _range_gen(),
                status_code=206,
                media_type=mime,
                headers={
                    "Content-Range": f"bytes {start}-{end}/{file_size}",
                    "Accept-Ranges": "bytes",
                    "Content-Length": str(length),
                    "Content-Disposition": f'attachment; filename="{path.name}"',
                },
            )
        return FileResponse(path, media_type=mime, filename=path.name)

    @router.delete("/turbo/file/{filename}")
    async def turbo_v3_delete_file(filename: str, request: Request) -> Dict[str, Any]:
        require_admin(request)
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists():
            raise HTTPException(404, "File not found")
        path.unlink()
        return {"ok": True, "deleted": path.name}

    @router.post("/turbo/file/{filename}/merkle")
    async def turbo_v3_merkle(filename: str) -> Dict[str, Any]:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists():
            raise HTTPException(404, "File not found")
        res = await asyncio.to_thread(compute_file_merkle, path)
        res.pop("leaves", None)
        return {"ok": True, "filename": path.name, **res}

    # -----------------------------------------------------------------------
    # 3. RAM-Only Ephemeral Drops (Zero-SSD Touch, Auto-Scrub on Read)
    # -----------------------------------------------------------------------

    @router.post("/ram-drop")
    async def ram_drop_create(data: RamDropCreate, request: Request) -> Dict[str, Any]:
        nonlocal _ram_bytes_used
        _cleanup_expired_mem()
        if data.text is None and not data.filename:
            raise HTTPException(400, "Provide text or upload bytes via /api/v3/ram-drop/upload")
        raw = (data.text or "").encode("utf-8")
        if len(raw) > 32 * 1024 * 1024:
            raise HTTPException(413, "Single RAM drop limited to 32 MB")
        with _lock:
            if _ram_bytes_used + len(raw) > RAM_DROP_MAX_TOTAL:
                raise HTTPException(413, "RAM drop pool full — wait for active drops to expire or be consumed")
            token = "ram_" + b64url_encode(secrets.token_bytes(10))
            _ram_drops[token] = {
                "token": token,
                "title": data.title[:100],
                "filename": _sanitize_name(data.filename) if data.filename else None,
                "mime": "text/plain; charset=utf-8" if data.text is not None else "application/octet-stream",
                "data": raw,
                "is_text": data.text is not None,
                "burn_after_read": bool(data.burn_after_read),
                "max_reads": max(1, int(data.max_reads)),
                "reads": 0,
                "expires_at": _now() + max(30, min(3600, int(data.ttl_seconds))),
                "created_at": _now(),
            }
            _ram_bytes_used += len(raw)
        return {"ok": True, "token": token, "size": len(raw), "expires_at": _ram_drops[token]["expires_at"]}

    @router.post("/ram-drop/upload")
    async def ram_drop_upload(
        request: Request,
        filename: str = Query("secret.bin"),
        ttl_seconds: int = Query(600, ge=30, le=3600),
        burn_after_read: bool = Query(True),
    ) -> Dict[str, Any]:
        nonlocal _ram_bytes_used
        _cleanup_expired_mem()
        raw = await request.body()
        if len(raw) > 64 * 1024 * 1024:
            raise HTTPException(413, "Binary RAM drop limited to 64 MB")
        with _lock:
            if _ram_bytes_used + len(raw) > RAM_DROP_MAX_TOTAL:
                raise HTTPException(413, "RAM drop pool full")
            token = "ram_" + b64url_encode(secrets.token_bytes(10))
            safe = _sanitize_name(filename)
            _ram_drops[token] = {
                "token": token,
                "title": safe,
                "filename": safe,
                "mime": mimetypes.guess_type(safe)[0] or "application/octet-stream",
                "data": raw,
                "is_text": False,
                "burn_after_read": burn_after_read,
                "max_reads": 1 if burn_after_read else 10,
                "reads": 0,
                "expires_at": _now() + ttl_seconds,
                "created_at": _now(),
            }
            _ram_bytes_used += len(raw)
        return {"ok": True, "token": token, "filename": safe, "size": len(raw)}

    @router.get("/ram-drop/{token}")
    async def ram_drop_read(token: str) -> Response:
        nonlocal _ram_bytes_used
        _cleanup_expired_mem()
        with _lock:
            item = _ram_drops.get(token)
            if not item:
                raise HTTPException(404, "RAM drop expired, already burned, or not found")
            item["reads"] += 1
            data = bytes(item["data"])
            is_text = item["is_text"]
            mime = item["mime"]
            fname = item["filename"]
            should_burn = item["burn_after_read"] or item["reads"] >= item["max_reads"]
            if should_burn:
                _ram_drops.pop(token, None)
                _ram_bytes_used = max(0, _ram_bytes_used - len(data))

        if is_text:
            return Response(
                content=json.dumps({"ok": True, "token": token, "text": data.decode("utf-8", errors="replace"), "burned": should_burn}),
                media_type="application/json",
                headers={"Cache-Control": "no-store"},
            )
        return Response(
            content=data,
            media_type=mime,
            headers={
                "Content-Disposition": f'attachment; filename="{fname or token}"',
                "Cache-Control": "no-store",
                "X-RAM-Burned": "true" if should_burn else "false",
            },
        )

    # -----------------------------------------------------------------------
    # 4. 1-to-Many LAN Swarm Engine (BitTorrent-Style Chunk Fan-Out)
    # -----------------------------------------------------------------------

    @router.post("/swarm/create")
    async def swarm_create(data: SwarmCreate) -> Dict[str, Any]:
        chunk_size = max(512 * 1024, min(16 * 1024 * 1024, int(data.chunk_size)))
        if data.source_kind == "direct_drop" and data.filename:
            path = _safe_child(direct_drops_dir, _sanitize_name(data.filename))
            if not path.exists():
                raise HTTPException(404, "Source file not found in direct_drops")
            size = path.stat().st_size
            chunk_count = math.ceil(size / chunk_size) if size > 0 else 1
            swarm_id = "swm_" + b64url_encode(secrets.token_bytes(8))
            with _lock:
                _swarms[swarm_id] = {
                    "id": swarm_id,
                    "filename": path.name,
                    "path": path,
                    "size": size,
                    "chunk_size": chunk_size,
                    "chunk_count": chunk_count,
                    "peers": {"host": {"name": "Host Seeder", "url": None, "chunks": set(range(chunk_count)), "last_seen": _now()}},
                    "created_at": _now(),
                }
            return {
                "ok": True,
                "swarm_id": swarm_id,
                "filename": path.name,
                "size": size,
                "chunk_size": chunk_size,
                "chunk_count": chunk_count,
            }
        raise HTTPException(400, "Specify source_kind='direct_drop' and filename")

    @router.get("/swarm")
    async def swarm_list() -> Dict[str, Any]:
        with _lock:
            out = [
                {
                    "swarm_id": s["id"],
                    "filename": s["filename"],
                    "size": s["size"],
                    "chunk_size": s["chunk_size"],
                    "chunk_count": s["chunk_count"],
                    "peer_count": len(s["peers"]),
                }
                for s in _swarms.values()
            ]
        return {"swarms": out}

    @router.post("/swarm/{swarm_id}/join")
    async def swarm_join(swarm_id: str, data: SwarmJoin) -> Dict[str, Any]:
        with _lock:
            sw = _swarms.get(swarm_id)
            if not sw:
                raise HTTPException(404, "Swarm not found")
            sw["peers"][data.peer_id] = {
                "name": data.peer_name[:50],
                "url": data.peer_url,
                "chunks": set(),
                "last_seen": _now(),
            }
        return {"ok": True, "swarm_id": swarm_id, "chunk_count": sw["chunk_count"], "chunk_size": sw["chunk_size"], "size": sw["size"]}

    @router.post("/swarm/{swarm_id}/have")
    async def swarm_have(swarm_id: str, data: SwarmHave) -> Dict[str, Any]:
        with _lock:
            sw = _swarms.get(swarm_id)
            if not sw:
                raise HTTPException(404, "Swarm not found")
            peer = sw["peers"].setdefault(data.peer_id, {"name": data.peer_id, "url": None, "chunks": set(), "last_seen": _now()})
            peer["chunks"].update(i for i in data.chunk_indices if 0 <= i < sw["chunk_count"])
            peer["last_seen"] = _now()
        return {"ok": True, "owned_count": len(peer["chunks"])}

    @router.get("/swarm/{swarm_id}/status")
    async def swarm_status(swarm_id: str) -> Dict[str, Any]:
        with _lock:
            sw = _swarms.get(swarm_id)
            if not sw:
                raise HTTPException(404, "Swarm not found")
            peers = [
                {"peer_id": pid, "name": p["name"], "url": p["url"], "chunk_count": len(p["chunks"]), "last_seen": p["last_seen"]}
                for pid, p in sw["peers"].items()
            ]
        return {
            "swarm_id": swarm_id,
            "filename": sw["filename"],
            "size": sw["size"],
            "chunk_size": sw["chunk_size"],
            "chunk_count": sw["chunk_count"],
            "peers": peers,
        }

    @router.get("/swarm/{swarm_id}/chunk/{chunk_index}")
    async def swarm_get_chunk(swarm_id: str, chunk_index: int) -> Response:
        with _lock:
            sw = _swarms.get(swarm_id)
        if not sw:
            raise HTTPException(404, "Swarm not found")
        if chunk_index < 0 or chunk_index >= sw["chunk_count"]:
            raise HTTPException(400, "Invalid chunk index")
        offset = chunk_index * sw["chunk_size"]

        def _read() -> bytes:
            with open(sw["path"], "rb") as fp:
                fp.seek(offset)
                return fp.read(sw["chunk_size"])

        data = await asyncio.to_thread(_read)
        return Response(
            content=data,
            media_type="application/octet-stream",
            headers={"X-Chunk-Hash": fast_hash_bytes(b"\x00" + data), "Cache-Control": "no-store"},
        )

    # -----------------------------------------------------------------------
    # 5. Delta Sync (Only Changed Chunks!) & Live Sync Folders
    # -----------------------------------------------------------------------

    @router.post("/delta/diff")
    async def delta_diff(data: DeltaDiffRequest) -> Dict[str, Any]:
        path = _safe_child(direct_drops_dir, _sanitize_name(data.target_filename))
        if not path.exists():
            return {"exists": False, "missing_indices": list(range(len(data.chunk_hashes))), "matched_count": 0}
        chunk_size = max(256 * 1024, min(32 * 1024 * 1024, int(data.chunk_size)))

        def _diff() -> List[int]:
            missing: List[int] = []
            with open(path, "rb") as fp:
                for idx, client_h in enumerate(data.chunk_hashes):
                    buf = fp.read(chunk_size)
                    if not buf:
                        missing.append(idx)
                        continue
                    srv_h = fast_hash_bytes(b"\x00" + buf)
                    if srv_h != client_h:
                        missing.append(idx)
            return missing

        missing = await asyncio.to_thread(_diff)
        matched = max(0, len(data.chunk_hashes) - len(missing))
        return {
            "exists": True,
            "filename": path.name,
            "total_chunks": len(data.chunk_hashes),
            "matched_count": matched,
            "missing_indices": missing,
            "savings_percent": round((matched / len(data.chunk_hashes)) * 100, 1) if data.chunk_hashes else 0.0,
        }

    @router.get("/sync/folders")
    async def sync_list_folders() -> Dict[str, Any]:
        rows = db.all("SELECT * FROM sync_folders ORDER BY created_at DESC")
        folders = []
        for r in rows:
            fdir = sync_root / r["id"]
            fcount = sum(1 for p in fdir.rglob("*") if p.is_file()) if fdir.exists() else 0
            fsize = sum(p.stat().st_size for p in fdir.rglob("*") if p.is_file()) if fdir.exists() else 0
            folders.append({"id": r["id"], "name": r["name"], "description": r["description"], "file_count": fcount, "total_size": fsize, "created_at": r["created_at"]})
        return {"folders": folders}

    @router.post("/sync/folders")
    async def sync_create_folder(data: SyncFolderCreate, request: Request) -> Dict[str, Any]:
        actor_id, _, _, _ = resolve_actor(request)
        fid = "sfd_" + b64url_encode(secrets.token_bytes(8))
        (sync_root / fid).mkdir(parents=True, exist_ok=True)
        db.execute(
            "INSERT INTO sync_folders(id, name, description, owner_id, created_at) VALUES(?,?,?,?,?)",
            (fid, data.name.strip()[:80], (data.description or "")[:200], actor_id, _now()),
        )
        return {"ok": True, "folder_id": fid, "name": data.name.strip()[:80]}

    @router.post("/sync/folders/{folder_id}/diff")
    async def sync_folder_diff(folder_id: str, data: SyncManifestRequest) -> Dict[str, Any]:
        fdir = _safe_child(sync_root, folder_id)
        if not fdir.exists():
            raise HTTPException(404, "Sync folder not found")
        server_files: Dict[str, Dict[str, Any]] = {}
        for p in fdir.rglob("*"):
            if p.is_file():
                rel = str(p.relative_to(fdir)).replace("\\", "/")
                st = p.stat()
                server_files[rel] = {
                    "size": st.st_size,
                    "mtime": int(st.st_mtime),
                    "hash": fast_hash_bytes(p.read_bytes()) if st.st_size <= 64 * 1024 * 1024 else None,
                }
        need_upload: List[str] = []
        need_download: List[str] = []
        for rel, meta in data.files.items():
            sm = server_files.get(rel)
            if not sm or (meta.get("hash") and sm.get("hash") and meta["hash"] != sm["hash"]) or meta.get("size") != sm.get("size"):
                if not sm or int(meta.get("mtime", 0)) >= sm["mtime"]:
                    need_upload.append(rel)
                else:
                    need_download.append(rel)
        for rel in server_files:
            if rel not in data.files:
                need_download.append(rel)
        return {"need_upload": sorted(need_upload), "need_download": sorted(need_download), "server_files": server_files}

    @router.put("/sync/folders/{folder_id}/file")
    async def sync_upload_file(folder_id: str, request: Request, path: str = Query(...)) -> Dict[str, Any]:
        fdir = _safe_child(sync_root, folder_id)
        if not fdir.exists():
            raise HTTPException(404, "Sync folder not found")
        target = _safe_child(fdir, path)
        target.parent.mkdir(parents=True, exist_ok=True)
        body = await request.body()
        await asyncio.to_thread(target.write_bytes, body)
        return {"ok": True, "path": _sanitize_rel_path(path), "size": len(body), "hash": fast_hash_bytes(body)}

    @router.get("/sync/folders/{folder_id}/file")
    async def sync_download_file(folder_id: str, path: str = Query(...)) -> FileResponse:
        fdir = _safe_child(sync_root, folder_id)
        target = _safe_child(fdir, path)
        if not target.exists() or not target.is_file():
            raise HTTPException(404, "File not found in sync folder")
        return FileResponse(target, filename=target.name)

    # -----------------------------------------------------------------------
    # 6. Remote Archive Explorer (.zip / .tar / .tar.gz without full download!)
    # -----------------------------------------------------------------------

    @router.get("/archive/list")
    async def archive_list(filename: str = Query(...)) -> Dict[str, Any]:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists():
            raise HTTPException(404, "Archive not found in direct_drops")

        def _list_entries() -> List[Dict[str, Any]]:
            entries: List[Dict[str, Any]] = []
            if zipfile.is_zipfile(path):
                with zipfile.ZipFile(path, "r") as zf:
                    for info in zf.infolist()[:500]:
                        entries.append({"name": info.filename, "size": info.file_size, "compressed_size": info.compress_size, "is_dir": info.is_dir()})
            elif tarfile.is_tarfile(path):
                with tarfile.open(path, "r:*") as tf:
                    for m in tf.getmembers()[:500]:
                        entries.append({"name": m.name, "size": m.size, "compressed_size": m.size, "is_dir": m.isdir()})
            else:
                raise HTTPException(400, "Unsupported archive format (supports .zip, .tar, .tar.gz, .tar.bz2, .tar.xz)")
            return entries

        entries = await asyncio.to_thread(_list_entries)
        return {"ok": True, "filename": path.name, "entry_count": len(entries), "entries": entries}

    @router.get("/archive/extract")
    async def archive_extract_member(filename: str = Query(...), member: str = Query(...)) -> Response:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists():
            raise HTTPException(404, "Archive not found")
        clean_member = member.replace("\\", "/")
        if clean_member.startswith("/") or ".." in clean_member.split("/"):
            raise HTTPException(400, "Unsafe archive member path")

        def _extract() -> Tuple[bytes, str]:
            if zipfile.is_zipfile(path):
                with zipfile.ZipFile(path, "r") as zf:
                    if clean_member not in zf.namelist():
                        raise HTTPException(404, "Member not found in archive")
                    return zf.read(clean_member), Path(clean_member).name
            elif tarfile.is_tarfile(path):
                with tarfile.open(path, "r:*") as tf:
                    m = tf.getmember(clean_member)
                    if not m.isfile():
                        raise HTTPException(400, "Not a regular file")
                    fobj = tf.extractfile(m)
                    if not fobj:
                        raise HTTPException(404, "Could not extract member")
                    return fobj.read(), Path(clean_member).name
            raise HTTPException(400, "Unsupported archive format")

        data, out_name = await asyncio.to_thread(_extract)
        mime = mimetypes.guess_type(out_name)[0] or "application/octet-stream"
        return Response(
            content=data,
            media_type=mime,
            headers={"Content-Disposition": f'attachment; filename="{out_name}"'},
        )

    # -----------------------------------------------------------------------
    # 7. Wi-Fi Direct / SoftAP Hotspot Boost & Network Bottleneck Analyzer
    # -----------------------------------------------------------------------

    @router.get("/hotspot/status")
    async def hotspot_status() -> Dict[str, Any]:
        net = await asyncio.to_thread(_detect_wifi_status)
        return {
            "network": net,
            "active_hotspot": {
                "active": bool(_active_hotspot.get("active") or net["hotspot_active"]),
                "ssid": _active_hotspot.get("ssid") or net.get("hotspot_ssid"),
                "has_password": bool(_active_hotspot.get("password")),
                "band": _active_hotspot.get("band", "a"),
                "host_ips": get_local_ips(),
                "port": web_port_getter(),
            },
        }

    @router.post("/hotspot/enable")
    async def hotspot_enable(data: HotspotEnable, request: Request) -> Dict[str, Any]:
        require_admin(request)
        ssid = (data.ssid or f"SecureDrop-{secrets.token_hex(2).upper()}")[:32]
        password = data.password or secrets.token_urlsafe(9)
        band = "a" if data.band in ("a", "5", "5ghz") else "bg"
        try:
            subprocess.check_call(
                ["nmcli", "dev", "wifi", "hotspot", "ssid", ssid, "band", band, "password", password],
                stderr=subprocess.STDOUT,
                timeout=15,
            )
            _active_hotspot.update({"active": True, "ssid": ssid, "password": password, "band": band})
            return {"ok": True, "ssid": ssid, "password": password, "band": band, "qr_url": "/api/v3/hotspot/qr"}
        except Exception as e:
            raise HTTPException(
                500,
                f"Could not start hotspot via nmcli (may require root or a second Wi-Fi adapter): {e}",
            )

    @router.post("/hotspot/disable")
    async def hotspot_disable(request: Request) -> Dict[str, Any]:
        require_admin(request)
        try:
            subprocess.call(["nmcli", "con", "down", "Hotspot"], stderr=subprocess.DEVNULL, timeout=10)
        except Exception:
            pass
        _active_hotspot.clear()
        return {"ok": True}

    @router.get("/hotspot/qr")
    async def hotspot_qr() -> Response:
        ssid = _active_hotspot.get("ssid")
        password = _active_hotspot.get("password")
        if not ssid or not password:
            raise HTTPException(404, "No active managed hotspot")
        wifi_uri = f"WIFI:T:WPA;S:{ssid};P:{password};;"
        img = qrcode.make(wifi_uri)
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return Response(content=buf.getvalue(), media_type="image/png", headers={"Cache-Control": "no-store"})

    # -----------------------------------------------------------------------
    # 8. Ed25519 Node Identity & TOFU Peer Key Pinning
    # -----------------------------------------------------------------------

    @router.get("/identity")
    async def get_identity(nonce: Optional[str] = None) -> Dict[str, Any]:
        payload: Dict[str, Any] = {
            "algo": "Ed25519",
            "public_key_b64": node_identity.public_key_b64(),
            "fingerprint": node_identity.fingerprint(),
        }
        if nonce:
            payload["nonce"] = nonce
            payload["signature_b64"] = node_identity.sign(nonce.encode("utf-8"))
        return payload

    @router.get("/identity/pins")
    async def list_pinned_keys() -> Dict[str, Any]:
        rows = db.all("SELECT * FROM peer_keys ORDER BY pinned_at DESC")
        return {"pins": [dict(r) for r in rows]}

    @router.post("/identity/pin")
    async def pin_peer_key(data: PeerKeyPin) -> Dict[str, Any]:
        try:
            raw_pub = b64url_decode(data.public_key_b64)
            if len(raw_pub) != 32:
                raise ValueError("Ed25519 public key must be 32 bytes")
        except Exception as e:
            raise HTTPException(400, f"Invalid Ed25519 public key: {e}")

        fp_hex = fast_hash_bytes(raw_pub)[:32].upper()
        fp = ":".join(fp_hex[i : i + 4] for i in range(0, 32, 4))
        existing = db.one("SELECT * FROM peer_keys WHERE device_id=?", (data.device_id,))
        if existing and existing["public_key_b64"] != data.public_key_b64:
            raise HTTPException(
                409,
                f"MITM WARNING: Pinned Ed25519 key mismatch for {data.device_id}! Expected {existing['fingerprint']}, got {fp}",
            )
        t = _now()
        db.execute(
            "INSERT OR REPLACE INTO peer_keys(device_id, public_key_b64, fingerprint, label, pinned_at, last_verified) VALUES(?,?,?,?,?,?)",
            (data.device_id, data.public_key_b64, fp, (data.label or data.device_id)[:60], existing["pinned_at"] if existing else t, t),
        )
        return {"ok": True, "status": "verified" if existing else "pinned", "fingerprint": fp}

    # -----------------------------------------------------------------------
    # 9. PAKE / Magic-Wormhole Style Word-Phrase Rendezvous
    # -----------------------------------------------------------------------

    @router.post("/wormhole/create")
    async def wormhole_create(data: WormholeCreate) -> Dict[str, Any]:
        _cleanup_expired_mem()
        with _lock:
            code = generate_wormhole_code()
            for _ in range(20):
                if code not in _wormholes:
                    break
                code = generate_wormhole_code()
            _wormholes[code] = {
                "code": code,
                "sender_pubkey": data.sender_pubkey,
                "receiver_pubkey": None,
                "metadata": data.metadata or {},
                "expires_at": _now() + max(60, min(3600, int(data.ttl_seconds))),
            }
        return {"ok": True, "code": code, "expires_at": _wormholes[code]["expires_at"]}

    @router.post("/wormhole/claim")
    async def wormhole_claim(data: WormholeClaim) -> Dict[str, Any]:
        _cleanup_expired_mem()
        code = (data.code or "").strip().lower()
        with _lock:
            wh = _wormholes.get(code)
            if not wh:
                raise HTTPException(404, "Wormhole code not found or expired")
            if wh["receiver_pubkey"] is not None:
                raise HTTPException(409, "Wormhole code already claimed")
            wh["receiver_pubkey"] = data.receiver_pubkey
        await broadcast_coro(
            {"type": "wormhole_claimed", "code": code, "receiver_pubkey": data.receiver_pubkey}
        )
        return {"ok": True, "code": code, "sender_pubkey": wh["sender_pubkey"], "metadata": wh["metadata"]}

    @router.get("/wormhole/{code}")
    async def wormhole_status(code: str) -> Dict[str, Any]:
        _cleanup_expired_mem()
        wh = _wormholes.get((code or "").strip().lower())
        if not wh:
            raise HTTPException(404, "Wormhole code not found or expired")
        return {
            "code": wh["code"],
            "claimed": wh["receiver_pubkey"] is not None,
            "sender_pubkey": wh["sender_pubkey"],
            "receiver_pubkey": wh["receiver_pubkey"],
            "metadata": wh["metadata"],
            "expires_at": wh["expires_at"],
        }

    # -----------------------------------------------------------------------
    # 10. Live Clipboard Image / Screenshot Sync
    # -----------------------------------------------------------------------

    @router.post("/clipboard/image")
    async def clipboard_image_push(data: ClipboardImageCreate, request: Request) -> Dict[str, Any]:
        _cleanup_expired_mem()
        _, sender_name, _, _ = resolve_actor(request)
        try:
            raw = b64url_decode(data.data_b64.split(",", 1)[-1]) if "," not in data.data_b64 else __import__("base64").b64decode(data.data_b64.split(",", 1)[-1])
        except Exception:
            raise HTTPException(400, "Invalid base64 image payload")
        if len(raw) > 15 * 1024 * 1024:
            raise HTTPException(413, "Clipboard image limited to 15 MB")
        img_id = "cimg_" + b64url_encode(secrets.token_bytes(8))
        mime = data.mime if data.mime.startswith("image/") else "image/png"
        entry = {
            "id": img_id,
            "filename": _sanitize_name(data.filename),
            "mime": mime,
            "size": len(raw),
            "sender_name": sender_name,
            "data": raw,
            "created_at": _now(),
            "expires_at": _now() + max(60, min(86400, int(data.ttl_seconds))),
        }
        with _lock:
            _clipboard_images[img_id] = entry
        await broadcast_coro(
            {
                "type": "clipboard_image_shared",
                "image": {
                    "id": img_id,
                    "filename": entry["filename"],
                    "mime": mime,
                    "size": len(raw),
                    "sender_name": sender_name,
                    "url": f"/api/v3/clipboard/image/{img_id}",
                    "created_at": entry["created_at"],
                },
            }
        )
        return {"ok": True, "id": img_id, "url": f"/api/v3/clipboard/image/{img_id}"}

    @router.get("/clipboard/images")
    async def clipboard_image_list() -> Dict[str, Any]:
        _cleanup_expired_mem()
        with _lock:
            items = [
                {
                    "id": v["id"],
                    "filename": v["filename"],
                    "mime": v["mime"],
                    "size": v["size"],
                    "sender_name": v["sender_name"],
                    "url": f"/api/v3/clipboard/image/{v['id']}",
                    "created_at": v["created_at"],
                }
                for v in sorted(_clipboard_images.values(), key=lambda x: x["created_at"], reverse=True)
            ]
        return {"images": items}

    @router.get("/clipboard/image/{img_id}")
    async def clipboard_image_get(img_id: str) -> Response:
        _cleanup_expired_mem()
        item = _clipboard_images.get(img_id)
        if not item:
            raise HTTPException(404, "Clipboard image expired or not found")
        return Response(content=item["data"], media_type=item["mime"], headers={"Cache-Control": "no-store"})

    # -----------------------------------------------------------------------
    # 11. Content-Addressable Deduplication (Instant 0.1s Duplicate Uploads)
    # -----------------------------------------------------------------------

    @router.post("/cas/check")
    async def cas_check(data: CasCheckRequest) -> Dict[str, Any]:
        row = db.one("SELECT * FROM cas_index WHERE cas_id=? AND size=?", (data.cas_id, data.size))
        if not row:
            return {"hit": False}
        src = _safe_child(direct_drops_dir, _sanitize_name(row["filename"]))
        if not src.exists():
            db.execute("DELETE FROM cas_index WHERE cas_id=?", (data.cas_id,))
            return {"hit": False}
        return {"hit": True, "existing_filename": src.name, "size": row["size"], "saved_path": str(src)}

    @router.post("/cas/register")
    async def cas_register(data: CasRegisterRequest) -> Dict[str, Any]:
        safe = _sanitize_name(data.filename)
        src = _safe_child(direct_drops_dir, safe)
        if not src.exists():
            raise HTTPException(404, "File not found in direct_drops")
        db.execute(
            "INSERT OR REPLACE INTO cas_index(cas_id, filename, size, created_at) VALUES(?,?,?,?)",
            (data.cas_id, safe, int(data.size), _now()),
        )
        return {"ok": True, "cas_id": data.cas_id, "filename": safe}

    # -----------------------------------------------------------------------
    # 12. Block-Level Delta Patch (Write ONLY Changed Chunks In-Place!)
    # -----------------------------------------------------------------------

    @router.put("/delta/patch/{filename}/{chunk_index}")
    async def delta_patch_chunk(filename: str, chunk_index: int, request: Request) -> Dict[str, Any]:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists():
            raise HTTPException(404, "Target file not found for delta patch")
        offset = int(request.headers.get("x-chunk-offset") or 0)
        if offset < 0:
            raise HTTPException(400, "Invalid offset")
        body = await request.body()
        def _pwrite() -> None:
            fd = os.open(str(path), os.O_RDWR)
            try:
                os.pwrite(fd, body, offset)
            finally:
                os.close(fd)
        await asyncio.to_thread(_pwrite)
        return {"ok": True, "filename": path.name, "chunk_index": chunk_index, "patched_bytes": len(body)}

    # -----------------------------------------------------------------------
    # 13. Rich In-Browser File Preview (Code / Text / Markdown / JSON / Logs)
    # -----------------------------------------------------------------------

    @router.get("/turbo/preview/{filename}")
    async def turbo_preview_file(filename: str) -> Dict[str, Any]:
        path = _safe_child(direct_drops_dir, _sanitize_name(filename))
        if not path.exists() or not path.is_file():
            raise HTTPException(404, "File not found")
        size = path.stat().st_size
        ext = path.suffix.lower()
        text_exts = {".txt", ".md", ".json", ".py", ".ts", ".tsx", ".js", ".css", ".html", ".log", ".csv", ".yml", ".yaml", ".toml", ".sh", ".sql", ".xml", ".env", ".cfg", ".ini"}
        is_text = ext in text_exts or size < 128 * 1024
        if is_text:
            with open(path, "rb") as fp:
                raw = fp.read(256 * 1024)
            try:
                text = raw.decode("utf-8")
                return {"ok": True, "kind": "text", "filename": path.name, "size": size, "truncated": size > 256 * 1024, "content": text}
            except UnicodeDecodeError:
                pass
        mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        return {"ok": True, "kind": "media" if mime.startswith(("image/", "video/", "audio/", "application/pdf")) else "binary", "mime": mime, "filename": path.name, "size": size, "url": f"/api/v3/turbo/download/{path.name}"}

    # -----------------------------------------------------------------------
    # 14. Streaming Folder Upload (Preserves Nested Directory Tree Safely)
    # -----------------------------------------------------------------------

    @router.put("/folder/upload")
    async def folder_upload_file(request: Request, folder: str = Query(...), path: str = Query(...)) -> Dict[str, Any]:
        safe_folder = _sanitize_name(folder)
        base = _safe_child(direct_drops_dir, safe_folder)
        base.mkdir(parents=True, exist_ok=True)
        target = _safe_child(base, path)
        target.parent.mkdir(parents=True, exist_ok=True)
        body = await request.body()
        await asyncio.to_thread(target.write_bytes, body)
        return {"ok": True, "folder": safe_folder, "path": _sanitize_rel_path(path), "size": len(body)}

    return router
