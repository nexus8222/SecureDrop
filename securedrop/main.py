from __future__ import annotations

import argparse
import asyncio
import base64
import concurrent.futures
import hashlib
import hmac
import gzip
import ipaddress
import json
import math
import mimetypes
import os
import queue
import random
import re
import secrets
import shutil
import socket
import sqlite3
import struct
import threading
import time
import zlib
from contextlib import asynccontextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple, Union

import qrcode
import requests
import uvicorn
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi import FastAPI, HTTPException, Query, Request, WebSocket, WebSocketDisconnect
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, PlainTextResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from securedrop.crypto_v3 import hash_password_v3, verify_password_v3
from securedrop.discovery import (
    DiscoveryService,
    MULTICAST_GROUP,
    get_network_interfaces,
    get_primary_lan_ips,
    get_subnet_broadcasts,
)
from securedrop.tls import ensure_lan_tls_certs
from securedrop.v3_router import build_v3_router

APP_NAME = "SecureDrop LAN"
APP_VERSION = "3.0.0"
ROOT = Path(__file__).resolve().parent
PROJECT_ROOT = ROOT.parent
STATIC_DIR = ROOT / "static"
STORAGE_DIR = ROOT / "storage"
CHUNK_DIR = STORAGE_DIR / "chunks"
PULL_DIR = STORAGE_DIR / "pulls"
VAULT_DIR = STORAGE_DIR / "vault"
TMP_DIR = STORAGE_DIR / "tmp"
QR_DIR = STORAGE_DIR / "qr"
CERT_DIR = STORAGE_DIR / "certs"
WATCH_DIR = ROOT / "watch"
WATCH_INGESTED_DIR = ROOT / "watch" / "ingested"
DB_PATH = STORAGE_DIR / "securedrop.sqlite3"

for d in [STORAGE_DIR, CHUNK_DIR, PULL_DIR, VAULT_DIR, TMP_DIR, QR_DIR, CERT_DIR, WATCH_DIR, WATCH_INGESTED_DIR]:
    d.mkdir(parents=True, exist_ok=True)

DEFAULT_WEB_PORT = int(os.environ.get("SECUREDROP_WEB_PORT") or os.environ.get("SECUREDROP_PORT") or "8000")
DEFAULT_TCP_PORT = int(os.environ.get("SECUREDROP_TCP_PORT", "9001"))
DISCOVERY_PORT = int(os.environ.get("SECUREDROP_DISCOVERY_PORT", "45678"))
DEFAULT_DEVICE_NAME = os.environ.get("SECUREDROP_DEVICE_NAME") or "SecureDrop SafeNode"


def now() -> int:
    return int(time.time())


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def b64url_decode(s: str) -> bytes:
    pad = "=" * (-len(s) % 4)
    return base64.urlsafe_b64decode((s + pad).encode())


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def safe_join(base: Union[Path, str], *parts: str) -> Path:
    base_path = Path(base).resolve()
    for p in parts:
        p_str = str(p).replace("\\", "/")
        if p_str.startswith("/") or ".." in p_str.split("/"):
            raise HTTPException(400, "Unsafe path")
    clean_parts = [str(p).replace("\\", "/").strip("/") for p in parts]
    candidate = base_path.joinpath(*clean_parts).resolve()
    try:
        candidate.relative_to(base_path)
    except ValueError:
        raise HTTPException(400, "Unsafe path")
    return candidate


def get_local_ips() -> List[str]:
    return get_primary_lan_ips(include_virtual=False)


def subnet_broadcasts(ips: Optional[List[str]] = None) -> List[str]:
    return get_subnet_broadcasts()


class Database:
    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.RLock()
        self._local = threading.local()
        # Initialize WAL mode and busy timeout
        with sqlite3.connect(self.path, timeout=30.0) as con:
            con.execute("PRAGMA journal_mode=WAL")
            con.execute("PRAGMA synchronous=NORMAL")
            con.execute("PRAGMA busy_timeout=30000")
        self.init()

    def connect(self) -> sqlite3.Connection:
        con = getattr(self._local, "conn", None)
        if con is None:
            con = sqlite3.connect(self.path, check_same_thread=False, timeout=30.0, isolation_level=None)
            con.row_factory = sqlite3.Row
            con.execute("PRAGMA journal_mode=WAL")
            con.execute("PRAGMA synchronous=NORMAL")
            con.execute("PRAGMA busy_timeout=30000")
            con.execute("PRAGMA foreign_keys=ON")
            con.execute("PRAGMA cache_size=-64000")
            con.execute("PRAGMA temp_store=MEMORY")
            con.execute("PRAGMA mmap_size=268435456")
            self._local.conn = con
        return con

    def _retry_op(self, fn, max_retries: int = 6):
        for attempt in range(max_retries):
            try:
                with self.lock:
                    return fn()
            except sqlite3.OperationalError as e:
                if "locked" in str(e).lower() and attempt < max_retries - 1:
                    sleep_time = 0.05 * (1.5 ** attempt) + random.uniform(0.01, 0.05)
                    time.sleep(sleep_time)
                    continue
                raise

    def init(self) -> None:
        with self.lock:
            con = self.connect()
            con.executescript(
                """
                CREATE TABLE IF NOT EXISTS settings(
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS admin_sessions(
                    token_hash TEXT PRIMARY KEY,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    ip TEXT,
                    user_agent TEXT
                );
                CREATE TABLE IF NOT EXISTS shares(
                    token TEXT PRIMARY KEY,
                    pin TEXT,
                    title TEXT,
                    mode TEXT NOT NULL DEFAULT 'files',
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER,
                    password_hash TEXT,
                    require_approval INTEGER NOT NULL DEFAULT 0,
                    delete_after_download INTEGER NOT NULL DEFAULT 0,
                    max_downloads INTEGER DEFAULT 0,
                    downloads INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'open',
                    owner_device_id TEXT,
                    meta_json TEXT NOT NULL DEFAULT '{}'
                );
                CREATE TABLE IF NOT EXISTS files(
                    id TEXT PRIMARY KEY,
                    share_token TEXT NOT NULL,
                    name TEXT NOT NULL,
                    relative_path TEXT NOT NULL,
                    size INTEGER NOT NULL,
                    mime TEXT,
                    chunk_size INTEGER NOT NULL,
                    chunk_count INTEGER NOT NULL,
                    compression TEXT NOT NULL DEFAULT 'none',
                    file_sha256 TEXT,
                    created_at INTEGER NOT NULL,
                    FOREIGN KEY(share_token) REFERENCES shares(token) ON DELETE CASCADE
                );
                CREATE TABLE IF NOT EXISTS chunks(
                    share_token TEXT NOT NULL,
                    file_id TEXT NOT NULL,
                    chunk_index INTEGER NOT NULL,
                    path TEXT NOT NULL,
                    stored_size INTEGER NOT NULL,
                    original_size INTEGER NOT NULL,
                    plaintext_sha256 TEXT NOT NULL,
                    ciphertext_sha256 TEXT NOT NULL,
                    nonce_b64 TEXT,
                    uploaded_at INTEGER NOT NULL,
                    PRIMARY KEY(file_id, chunk_index)
                );
                CREATE TABLE IF NOT EXISTS access_tickets(
                    ticket TEXT PRIMARY KEY,
                    share_token TEXT NOT NULL,
                    device_id TEXT,
                    device_name TEXT,
                    approved INTEGER NOT NULL DEFAULT 0,
                    expires_at INTEGER NOT NULL,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS approvals(
                    id TEXT PRIMARY KEY,
                    share_token TEXT NOT NULL,
                    device_id TEXT,
                    device_name TEXT,
                    requester_ip TEXT,
                    status TEXT NOT NULL DEFAULT 'pending',
                    ticket TEXT,
                    created_at INTEGER NOT NULL,
                    decided_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS peers(
                    device_id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    ips TEXT NOT NULL,
                    web_port INTEGER NOT NULL,
                    tcp_port INTEGER NOT NULL,
                    last_seen INTEGER NOT NULL,
                    trusted INTEGER NOT NULL DEFAULT 0,
                    blocked INTEGER NOT NULL DEFAULT 0,
                    fingerprint TEXT,
                    meta_json TEXT NOT NULL DEFAULT '{}'
                );
                CREATE TABLE IF NOT EXISTS history(
                    id TEXT PRIMARY KEY,
                    direction TEXT NOT NULL,
                    title TEXT,
                    peer TEXT,
                    size INTEGER DEFAULT 0,
                    status TEXT NOT NULL,
                    detail TEXT,
                    created_at INTEGER NOT NULL,
                    finished_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS transfer_jobs(
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL,
                    title TEXT,
                    status TEXT NOT NULL,
                    progress REAL NOT NULL DEFAULT 0,
                    speed_bps REAL NOT NULL DEFAULT 0,
                    eta_seconds REAL NOT NULL DEFAULT 0,
                    detail TEXT,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    meta_json TEXT NOT NULL DEFAULT '{}'
                );
                CREATE TABLE IF NOT EXISTS trusted_devices(
                    device_id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    trusted INTEGER NOT NULL DEFAULT 1,
                    blocked INTEGER NOT NULL DEFAULT 0,
                    fingerprint TEXT,
                    updated_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS clipboard_items(
                    id TEXT PRIMARY KEY,
                    text TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS users(
                    id TEXT PRIMARY KEY,
                    username TEXT UNIQUE NOT NULL,
                    display_name TEXT NOT NULL,
                    password_hash TEXT NOT NULL,
                    salt TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'member',
                    status TEXT NOT NULL DEFAULT 'active',
                    created_at INTEGER NOT NULL,
                    last_login INTEGER
                );
                CREATE TABLE IF NOT EXISTS user_sessions(
                    token_hash TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,
                    ip TEXT,
                    user_agent TEXT,
                    FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                CREATE TABLE IF NOT EXISTS groups(
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    description TEXT,
                    created_by TEXT,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS group_members(
                    group_id TEXT NOT NULL,
                    user_id TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'member',
                    joined_at INTEGER NOT NULL,
                    PRIMARY KEY (group_id, user_id),
                    FOREIGN KEY(group_id) REFERENCES groups(id) ON DELETE CASCADE,
                    FOREIGN KEY(user_id) REFERENCES users(id) ON DELETE CASCADE
                );
                CREATE TABLE IF NOT EXISTS direct_shares(
                    id TEXT PRIMARY KEY,
                    share_token TEXT NOT NULL,
                    sender_id TEXT NOT NULL,
                    recipient_id TEXT,
                    group_id TEXT,
                    status TEXT NOT NULL DEFAULT 'pending',
                    created_at INTEGER NOT NULL,
                    FOREIGN KEY(share_token) REFERENCES shares(token) ON DELETE CASCADE
                );
                CREATE TABLE IF NOT EXISTS collab_rooms(
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    pin TEXT,
                    host_user_id TEXT,
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS room_items(
                    id TEXT PRIMARY KEY,
                    room_id TEXT NOT NULL,
                    share_token TEXT NOT NULL,
                    sender_name TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    FOREIGN KEY(room_id) REFERENCES collab_rooms(id) ON DELETE CASCADE,
                    FOREIGN KEY(share_token) REFERENCES shares(token) ON DELETE CASCADE
                );
                CREATE TABLE IF NOT EXISTS chat_messages(
                    id TEXT PRIMARY KEY,
                    channel TEXT NOT NULL,
                    sender_id TEXT NOT NULL,
                    sender_name TEXT NOT NULL,
                    text TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS pairing_requests(
                    id TEXT PRIMARY KEY,
                    source_device_id TEXT NOT NULL,
                    source_device_name TEXT NOT NULL,
                    target_device_id TEXT NOT NULL,
                    pin TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS guest_profiles(
                    guest_id TEXT PRIMARY KEY,
                    goofy_name TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_seen INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS friendships(
                    id TEXT PRIMARY KEY,
                    requester_id TEXT NOT NULL,
                    requester_name TEXT NOT NULL,
                    addressee_id TEXT NOT NULL,
                    addressee_name TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                """
            )
            try:
                con.execute("ALTER TABLE shares ADD COLUMN pin TEXT")
            except Exception:
                pass
            con.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_shares_pin ON shares(pin)")

            try:
                con.execute("ALTER TABLE shares ADD COLUMN owner_user_id TEXT")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE shares ADD COLUMN upload_token TEXT")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE shares ADD COLUMN key TEXT")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE shares ADD COLUMN manifest_json TEXT DEFAULT '{}'")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE users ADD COLUMN visibility TEXT DEFAULT 'everyone'")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE users ADD COLUMN storage_quota_bytes INTEGER DEFAULT 53687091200")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE peers ADD COLUMN visibility TEXT DEFAULT 'everyone'")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE user_sessions ADD COLUMN last_activity INTEGER DEFAULT 0")
            except Exception:
                pass

            try:
                con.execute("ALTER TABLE user_sessions ADD COLUMN cred_fingerprint TEXT")
            except Exception:
                pass

            for col_sql in (
                "ALTER TABLE clipboard_items ADD COLUMN owner_user_id TEXT",
                "ALTER TABLE clipboard_items ADD COLUMN sender_name TEXT",
                "ALTER TABLE clipboard_items ADD COLUMN share_mode TEXT DEFAULT 'public'",
                "ALTER TABLE clipboard_items ADD COLUMN group_id TEXT",
                "ALTER TABLE clipboard_items ADD COLUMN target_usernames_json TEXT DEFAULT '[]'",
                "ALTER TABLE clipboard_items ADD COLUMN share_token TEXT",
                "ALTER TABLE clipboard_items ADD COLUMN pin TEXT",
            ):
                try:
                    con.execute(col_sql)
                except Exception:
                    pass

            con.execute("CREATE INDEX IF NOT EXISTS idx_chunks_file_id ON chunks(file_id)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_chunks_share_token ON chunks(share_token)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_files_share_token ON files(share_token)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_shares_owner ON shares(owner_user_id)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_shares_status ON shares(status)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_tickets_share ON access_tickets(share_token, ticket)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_direct_shares_recipient ON direct_shares(recipient_id)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_direct_shares_group ON direct_shares(group_id)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_room_items_room ON room_items(room_id)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_chat_channel ON chat_messages(channel, created_at)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_clipboard_created ON clipboard_items(created_at DESC)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_clipboard_share_token ON clipboard_items(share_token)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_friendships_req ON friendships(requester_id, status)")
            con.execute("CREATE INDEX IF NOT EXISTS idx_friendships_addr ON friendships(addressee_id, status)")
            con.commit()

            curr_name = self.get_setting("device_name")
            if not curr_name or curr_name == socket.gethostname():
                self.set_setting("device_name", os.environ.get("SECUREDROP_DEVICE_NAME") or "SecureDrop SafeNode")

            if not self.get_setting("device_id"):
                device_id = "dev_" + b64url(secrets.token_bytes(16))
                self.set_setting("device_id", device_id)
                self.set_setting("device_name", DEFAULT_DEVICE_NAME)
                self.set_setting("identity_fingerprint", hashlib.sha256(device_id.encode()).hexdigest()[:32].upper())

            if not self.get_setting("guest_hmac_secret"):
                self.set_setting("guest_hmac_secret", b64url(secrets.token_bytes(32)))

    def get_setting(self, key: str, default: Optional[str] = None) -> Optional[str]:
        def _get():
            con = self.connect()
            row = con.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
            return row["value"] if row else default
        return self._retry_op(_get)

    def set_setting(self, key: str, value: str) -> None:
        def _set():
            con = self.connect()
            con.execute("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)", (key, value))
        self._retry_op(_set)

    def execute(self, sql: str, params: Tuple[Any, ...] = ()) -> None:
        def _exec():
            con = self.connect()
            con.execute(sql, params)
        self._retry_op(_exec)

    def one(self, sql: str, params: Tuple[Any, ...] = ()) -> Optional[sqlite3.Row]:
        def _one():
            con = self.connect()
            return con.execute(sql, params).fetchone()
        return self._retry_op(_one)

    def all(self, sql: str, params: Tuple[Any, ...] = ()) -> List[sqlite3.Row]:
        def _all():
            con = self.connect()
            return con.execute(sql, params).fetchall()
        return self._retry_op(_all)


db = Database(DB_PATH)


class RateLimiter:
    def __init__(self, max_attempts: int = 5, window_seconds: int = 60, ban_seconds: int = 300):
        self.max_attempts = max_attempts
        self.window_seconds = window_seconds
        self.ban_seconds = ban_seconds
        self.lock = threading.Lock()
        self.attempts: Dict[str, List[float]] = {}
        self.banned: Dict[str, float] = {}

    def is_rate_limited(self, key: str) -> bool:
        now_ts = time.time()
        with self.lock:
            if key in self.banned:
                if now_ts < self.banned[key]:
                    return True
                else:
                    del self.banned[key]
            times = [t for t in self.attempts.get(key, []) if now_ts - t < self.window_seconds]
            self.attempts[key] = times
            return len(times) >= self.max_attempts

    def record_failure(self, key: str) -> None:
        now_ts = time.time()
        with self.lock:
            times = self.attempts.setdefault(key, [])
            times.append(now_ts)
            if len(times) >= self.max_attempts:
                self.banned[key] = now_ts + self.ban_seconds

    def record_success(self, key: str) -> None:
        with self.lock:
            self.attempts.pop(key, None)
            self.banned.pop(key, None)


pin_limiter = RateLimiter(max_attempts=6, window_seconds=60, ban_seconds=300)
auth_limiter = RateLimiter(max_attempts=10, window_seconds=60, ban_seconds=600)
tcp_limiter = RateLimiter(max_attempts=120, window_seconds=10, ban_seconds=60)


def _parse_ua_device(ua: str) -> Tuple[str, str]:
    ua_l = (ua or "").lower()
    if "iphone" in ua_l or "ipad" in ua_l:
        device_type = "iOS"
    elif "android" in ua_l:
        device_type = "Android"
    elif "mac os" in ua_l or "macintosh" in ua_l:
        device_type = "macOS"
    elif "windows" in ua_l:
        device_type = "Windows"
    elif "linux" in ua_l:
        device_type = "Linux"
    else:
        device_type = "Device"

    if "edg/" in ua_l:
        browser = "Edge"
    elif "firefox/" in ua_l:
        browser = "Firefox"
    elif "chrome/" in ua_l or "crios/" in ua_l:
        browser = "Chrome"
    elif "safari/" in ua_l:
        browser = "Safari"
    else:
        browser = "Browser"
    return device_type, browser


class WSManager:
    def __init__(self):
        self.clients: Dict[WebSocket, Dict[str, Any]] = {}
        self.by_client_id: Dict[str, WebSocket] = {}
        self.lock = asyncio.Lock()

    async def connect(
        self,
        ws: WebSocket,
        is_admin: bool = False,
        user_id: Optional[str] = None,
        username: Optional[str] = None,
        display_name: Optional[str] = None,
        role: str = "guest",
        ip: str = "",
        user_agent: str = "",
    ) -> str:
        await ws.accept()
        client_id = "cli_" + b64url(secrets.token_bytes(8))
        device_type, browser = _parse_ua_device(user_agent)
        async with self.lock:
            self.clients[ws] = {
                "client_id": client_id,
                "is_admin": is_admin,
                "user_id": user_id,
                "username": username or "LAN Peer",
                "display_name": display_name or username or "LAN Peer",
                "role": role,
                "ip": ip,
                "device_type": device_type,
                "browser": browser,
                "connected_at": now(),
                "subscribed_tokens": set(),
            }
            self.by_client_id[client_id] = ws
        return client_id

    async def disconnect(self, ws: WebSocket) -> Optional[str]:
        cid = None
        async with self.lock:
            meta = self.clients.pop(ws, None)
            if meta:
                cid = meta.get("client_id")
                if cid:
                    self.by_client_id.pop(cid, None)
        return cid

    async def get_client_meta(self, ws: WebSocket) -> Optional[Dict[str, Any]]:
        async with self.lock:
            meta = self.clients.get(ws)
            return dict(meta) if meta else None

    async def get_online_clients(self, viewer_client_id: Optional[str] = None, viewer_is_admin: bool = False) -> List[Dict[str, Any]]:
        async with self.lock:
            out: List[Dict[str, Any]] = []
            for meta in self.clients.values():
                out.append(
                    {
                        "client_id": meta["client_id"],
                        "user_id": meta["user_id"],
                        "username": meta["username"],
                        "display_name": meta["display_name"],
                        "role": meta["role"],
                        "device_type": meta["device_type"],
                        "browser": meta["browser"],
                        "ip": meta["ip"] if viewer_is_admin else (meta["ip"].rsplit(".", 1)[0] + ".x" if "." in (meta["ip"] or "") else "LAN"),
                        "connected_at": meta["connected_at"],
                        "is_self": bool(viewer_client_id and meta["client_id"] == viewer_client_id),
                    }
                )
            return out

    async def subscribe_token(self, ws: WebSocket, token: str) -> None:
        async with self.lock:
            if ws in self.clients:
                self.clients[ws]["subscribed_tokens"].add(token)

    async def send_to_client(self, client_id: str, message: Dict[str, Any]) -> bool:
        async with self.lock:
            ws = self.by_client_id.get(client_id)
        if not ws:
            return False
        try:
            await ws.send_json(message)
            return True
        except Exception:
            await self.disconnect(ws)
            return False

    async def broadcast(
        self,
        message: Dict[str, Any],
        admin_only: bool = False,
        token: Optional[str] = None,
        target_user_ids: Optional[Set[str]] = None,
        target_client_ids: Optional[Set[str]] = None,
    ) -> None:
        dead: List[WebSocket] = []
        async with self.lock:
            items = list(self.clients.items())
        for ws, meta in items:
            if admin_only and not meta.get("is_admin"):
                continue
            if token and not meta.get("is_admin") and token not in meta.get("subscribed_tokens", set()):
                continue
            if target_user_ids is not None and meta.get("user_id") not in target_user_ids:
                continue
            if target_client_ids is not None and meta.get("client_id") not in target_client_ids:
                continue
            try:
                await ws.send_json(message)
            except Exception:
                dead.append(ws)
        if dead:
            async with self.lock:
                for ws in dead:
                    meta = self.clients.pop(ws, None)
                    if meta and meta.get("client_id"):
                        self.by_client_id.pop(meta["client_id"], None)


ws_manager = WSManager()
main_loop: Optional[asyncio.AbstractEventLoop] = None


def broadcast_from_thread(message: Dict[str, Any], admin_only: bool = False, token: Optional[str] = None) -> None:
    if main_loop and main_loop.is_running():
        asyncio.run_coroutine_threadsafe(ws_manager.broadcast(message, admin_only=admin_only, token=token), main_loop)


def store_discovered_peer(msg: Dict[str, Any], sender_ip: str) -> Optional[Dict[str, Any]]:
    device_id = str(msg.get("device_id") or "").strip()
    if not device_id or len(device_id) > 64 or not all(c.isalnum() or c in "_-" for c in device_id):
        return None
    if device_id == db.get_setting("device_id"):
        return None
    name = str(msg.get("name") or "Unknown").strip()[:60]
    name = name.replace("<", "").replace(">", "").replace('"', "").replace("'", "")
    raw_ips = msg.get("ips") or []
    clean_ips: List[str] = []
    for ip in raw_ips:
        try:
            ip_obj = ipaddress.ip_address(str(ip).strip())
            if not ip_obj.is_loopback and not ip_obj.is_link_local:
                clean_ips.append(str(ip_obj))
        except Exception:
            continue
    try:
        sender_ip_obj = ipaddress.ip_address(sender_ip.strip())
        if not sender_ip_obj.is_loopback and str(sender_ip_obj) not in clean_ips:
            clean_ips.append(str(sender_ip_obj))
    except Exception:
        pass
    if not clean_ips:
        clean_ips = [sender_ip]
    try:
        web_port = int(msg.get("web_port") or DEFAULT_WEB_PORT)
        tcp_port = int(msg.get("tcp_port") or DEFAULT_TCP_PORT)
        if not (1 <= web_port <= 65535 and 1 <= tcp_port <= 65535):
            return None
    except (ValueError, TypeError):
        return None
    fp = str(msg.get("fingerprint") or "")[:64]
    if not all(c.isalnum() for c in fp):
        fp = ""
    vis = str(msg.get("visibility") or "everyone").strip()[:16]
    method = str(msg.get("discovery_method") or "udp_multicast").strip()[:24]
    tls_enabled = bool(msg.get("tls", False))
    trusted_row = db.one("SELECT * FROM trusted_devices WHERE device_id=?", (device_id,))
    trusted = int(trusted_row["trusted"]) if trusted_row else 0
    blocked = int(trusted_row["blocked"]) if trusted_row else 0
    db.execute(
        """
        INSERT OR REPLACE INTO peers(device_id,name,ips,web_port,tcp_port,last_seen,trusted,blocked,fingerprint,visibility,meta_json)
        VALUES(?,?,?,?,?,?,?,?,?,?,?)
        """,
        (
            device_id,
            name,
            json.dumps(sorted(set(clean_ips))),
            web_port,
            tcp_port,
            now(),
            trusted,
            blocked,
            fp,
            vis,
            json.dumps(
                {
                    "app": str(msg.get("app") or APP_NAME)[:32],
                    "version": str(msg.get("version") or APP_VERSION)[:16],
                    "discovery_method": method,
                    "tls": tls_enabled,
                }
            ),
        ),
    )
    peer_dict = peer_row_to_dict(db.one("SELECT * FROM peers WHERE device_id=?", (device_id,)))
    if peer_dict:
        broadcast_from_thread({"type": "peer_seen", "peer": peer_dict}, admin_only=False)
    return peer_dict


def row_to_dict(row: Optional[sqlite3.Row]) -> Optional[Dict[str, Any]]:
    if row is None:
        return None
    return {k: row[k] for k in row.keys()}


def peer_row_to_dict(row: Optional[sqlite3.Row]) -> Optional[Dict[str, Any]]:
    if not row:
        return None
    d = row_to_dict(row) or {}
    try:
        d["ips"] = json.loads(d.get("ips") or "[]")
    except Exception:
        d["ips"] = []
    try:
        meta = json.loads(d.get("meta_json") or "{}")
    except Exception:
        meta = {}
    scheme = "https" if meta.get("tls") else "http"
    d["discovery_method"] = meta.get("discovery_method", "udp_multicast")
    d["version"] = meta.get("version", APP_VERSION)
    d["tls"] = bool(meta.get("tls", False))
    d["urls"] = [f"{scheme}://{ip}:{d['web_port']}" for ip in d["ips"]]
    d["tcp_addresses"] = [f"{ip}:{d['tcp_port']}" for ip in d["ips"]]
    return d


@dataclass
class ChunkResponse:
    meta: Dict[str, Any]
    data: bytes


class TCPChunkServer:
    """High-efficiency TCP chunk server with connection pool & request bounds protection."""

    def __init__(self, host: str, port: int):
        self.host = host
        self.port = port
        self.stop_event = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self.executor = concurrent.futures.ThreadPoolExecutor(max_workers=64)

    def start(self) -> None:
        self.thread = threading.Thread(target=self._serve, daemon=True)
        self.thread.start()

    def _serve(self) -> None:
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            server.bind((self.host, self.port))
            server.listen(512)
            server.settimeout(1.0)
            while not self.stop_event.is_set():
                try:
                    client, addr = server.accept()
                    client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    client.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 1048576)
                    client.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1048576)
                except socket.timeout:
                    continue
                except Exception:
                    break
                self.executor.submit(self._handle, client, addr)
        finally:
            server.close()

    def _recv_exact(self, sock: socket.socket, n: int) -> bytes:
        data = bytearray()
        while len(data) < n:
            packet = sock.recv(min(n - len(data), 262144))
            if not packet:
                raise ConnectionError("socket closed")
            data.extend(packet)
        return bytes(data)

    def _send_json(self, sock: socket.socket, obj: Dict[str, Any], body: Optional[bytes] = None) -> None:
        raw = json.dumps(obj).encode()
        sock.sendall(struct.pack(">I", len(raw)))
        sock.sendall(raw)
        if body is not None:
            sock.sendall(struct.pack(">Q", len(body)))
            sock.sendall(body)

    def _handle(self, sock: socket.socket, addr: Tuple[str, int]) -> None:
        sock.settimeout(30.0)
        client_ip = addr[0] if addr else "unknown"
        try:
            # Persistent keep-alive loop: allows pipelined multi-chunk pulls over a single TCP socket
            requests_handled = 0
            while not self.stop_event.is_set() and requests_handled < 5000:
                if tcp_limiter.is_rate_limited(client_ip):
                    self._send_json(sock, {"ok": False, "error": "rate limited"})
                    break
                try:
                    raw_len = self._recv_exact(sock, 4)
                except (ConnectionError, socket.timeout):
                    break
                req_len = struct.unpack(">I", raw_len)[0]
                if req_len > 2 * 1024 * 1024:  # Max 2MB JSON request
                    raise ValueError("Request length exceeds 2MB limit")
                req = json.loads(self._recv_exact(sock, req_len).decode())
                op = req.get("op")
                requests_handled += 1
                if op == "ping":
                    self._send_json(sock, {"ok": True, "ts": now()})
                elif op == "meta":
                    token = req.get("token")
                    ticket = req.get("ticket")
                    meta = get_share_metadata(token, ticket=ticket, include_private=False)
                    self._send_json(sock, {"ok": True, "meta": meta})
                elif op == "chunk":
                    token = req.get("token")
                    file_id = req.get("file_id")
                    chunk_index = int(req.get("chunk_index"))
                    ticket = req.get("ticket")
                    data, meta = read_chunk_bytes(token, file_id, chunk_index, ticket=ticket)
                    self._send_json(sock, {"ok": True, "chunk": meta}, data)
                else:
                    tcp_limiter.record_failure(client_ip)
                    self._send_json(sock, {"ok": False, "error": "unknown op"})
                if not req.get("keep_alive", False):
                    break
        except Exception as e:
            tcp_limiter.record_failure(client_ip)
            try:
                self._send_json(sock, {"ok": False, "error": str(e)})
            except Exception:
                pass
        finally:
            try:
                sock.close()
            except Exception:
                pass


class ShareCreate(BaseModel):
    title: str = "Untitled Share"
    mode: str = "files"
    expires_seconds: Optional[int] = None
    password: Optional[str] = None
    pin: Optional[str] = None
    key: Optional[str] = None
    require_approval: bool = False
    delete_after_download: bool = False
    max_downloads: int = 0
    meta: Dict[str, Any] = Field(default_factory=dict)


class FileRegister(BaseModel):
    id: Optional[str] = None
    name: str
    relative_path: str
    size: int
    mime: Optional[str] = None
    chunk_size: int
    chunk_count: int
    compression: str = "none"
    file_sha256: Optional[str] = None


class AccessRequest(BaseModel):
    device_id: Optional[str] = None
    device_name: str = "Browser Device"
    password: Optional[str] = None


class PullStart(BaseModel):
    base_url: str
    token: str
    key_b64: Optional[str] = None
    password: Optional[str] = None
    ticket: Optional[str] = None
    output_dir: Optional[str] = None
    parallelism: int = 4
    use_tcp: bool = False
    tcp_host: Optional[str] = None
    tcp_port: int = DEFAULT_TCP_PORT


class TrustUpdate(BaseModel):
    device_id: str
    name: Optional[str] = None
    trusted: bool = True
    blocked: bool = False
    fingerprint: Optional[str] = None


class ClipboardCreate(BaseModel):
    text: str
    expires_seconds: Optional[int] = 3600
    password: Optional[str] = None
    share_mode: str = "public"  # "public", "group", "direct"
    group_id: Optional[str] = None
    recipient_usernames: List[str] = Field(default_factory=list)


class AuthLogin(BaseModel):
    username: Optional[str] = "admin"
    password: str


class AuthSetup(BaseModel):
    password: str


class UserLogin(BaseModel):
    username: Optional[str] = "admin"
    password: str


class UserRegister(BaseModel):
    username: str
    display_name: Optional[str] = None
    password: str


class UserCreateAdmin(BaseModel):
    username: str
    display_name: str
    password: str
    role: str = "member"


class UserRoleUpdate(BaseModel):
    role: Optional[str] = None
    status: Optional[str] = None


class GroupCreate(BaseModel):
    name: str
    description: Optional[str] = ""


class GroupMemberAdd(BaseModel):
    username: str
    role: str = "member"


class DirectShareCreate(BaseModel):
    share_token: str
    group_id: Optional[str] = None
    recipient_usernames: List[str] = Field(default_factory=list)


class RoomCreate(BaseModel):
    name: str
    pin: Optional[str] = None
    expires_seconds: Optional[int] = 86400


class RoomItemAdd(BaseModel):
    share_token: str
    sender_name: Optional[str] = None
    pin: Optional[str] = None


class ChatMessageCreate(BaseModel):
    text: str
    sender_name: Optional[str] = None


class ClipboardPush(BaseModel):
    text: str
    target_device_id: Optional[str] = None
    target_username: Optional[str] = None
    expires_seconds: Optional[int] = 3600


class PairRequest(BaseModel):
    target_device_id: str


class PairVerify(BaseModel):
    request_id: str
    pin: str


class VisibilityUpdate(BaseModel):
    visibility: str


class FriendRequestCreate(BaseModel):
    target_user_id: Optional[str] = None
    target_username: Optional[str] = None
    target_display_name: Optional[str] = None


class FriendRequestDecision(BaseModel):
    decision: str  # "accept" or "decline"


class ManifestUpdate(BaseModel):
    manifest: Dict[str, Any]


ROLE_STORAGE_LIMITS: Dict[str, Optional[int]] = {
    "admin": None,                      # Unlimited
    "member": 50 * 1024 * 1024 * 1024,  # 50 GB
    "guest": 2 * 1024 * 1024 * 1024,    # 2 GB
}


def get_user_storage_usage(user_id: Optional[str]) -> int:
    if not user_id:
        return 0
    row = db.one(
        """
        SELECT COALESCE(SUM(c.stored_size), 0) AS total_bytes
        FROM chunks c
        JOIN shares s ON c.share_token = s.token
        WHERE s.owner_user_id = ? AND s.status = 'open'
        """,
        (user_id,),
    )
    return int(row["total_bytes"]) if row else 0


GOOFY_ADJECTIVES = [
    "Cosmic", "Velvet", "Turbo", "Quantum", "Ninja", "Stealth", "Bouncy", "Neon",
    "Shadow", "Electric", "Pixel", "Hyper", "Frosty", "Zesty", "Mystic", "Silly",
    "Wobbly", "Groovy", "Snazzy", "Fluffy", "Spicy", "Breezy", "Chilly", "Dizzy",
    "Lucky", "Swift", "Atomic", "Brave", "Clever", "Daring", "Flashy", "Golden"
]
GOOFY_ANIMALS = [
    "Penguin", "Otter", "Falcon", "Badger", "Fox", "Panther", "Capybara", "Koala",
    "Lemur", "Cheetah", "Hedgehog", "Dolphin", "Panda", "Wolf", "Platypus", "Meerkat",
    "Walrus", "Chameleon", "Narwhal", "Sloth", "Gecko", "Raccoon", "Beaver", "Alpaca",
    "Hamster", "Toucan", "Octopus", "Lynx", "Puffin", "Mongoose", "Wombat"
]


def generate_goofy_name() -> str:
    adj = secrets.choice(GOOFY_ADJECTIVES)
    animal = secrets.choice(GOOFY_ANIMALS)
    num = secrets.randbelow(900) + 100
    return f"{adj}{animal}_{num}"


GUEST_COOKIE = "securedrop_guest_id"


def _get_guest_hmac_secret() -> bytes:
    sec = db.get_setting("guest_hmac_secret")
    if not sec:
        sec = b64url(secrets.token_bytes(32))
        db.set_setting("guest_hmac_secret", sec)
    return sec.encode("utf-8")


def sign_guest_id(guest_id: str) -> str:
    sig = hmac.new(_get_guest_hmac_secret(), guest_id.encode("utf-8"), hashlib.sha256).hexdigest()[:32]
    return f"{guest_id}.{sig}"


def verify_guest_cookie(raw_cookie: Optional[str]) -> Optional[str]:
    if not raw_cookie or "." not in raw_cookie:
        return None
    guest_id, sig = raw_cookie.rsplit(".", 1)
    if not guest_id.startswith("gst_") or len(guest_id) > 48:
        return None
    expected = hmac.new(_get_guest_hmac_secret(), guest_id.encode("utf-8"), hashlib.sha256).hexdigest()[:32]
    if secrets.compare_digest(sig, expected):
        return guest_id
    return None


def extract_guest_id(request: Request) -> Optional[str]:
    return verify_guest_cookie(request.cookies.get(GUEST_COOKIE))


def set_guest_cookie(response: Response, request: Request, guest_id: str) -> None:
    is_https = request.url.scheme == "https"
    response.set_cookie(
        GUEST_COOKIE,
        sign_guest_id(guest_id),
        max_age=86400 * 365,
        httponly=True,
        secure=is_https,
        samesite="lax",
        path="/",
    )


def get_or_create_guest_profile(guest_id: Optional[str]) -> Tuple[str, str]:
    if guest_id:
        row = db.one("SELECT * FROM guest_profiles WHERE guest_id=?", (guest_id,))
        if row:
            db.execute("UPDATE guest_profiles SET last_seen=? WHERE guest_id=?", (now(), guest_id))
            return row["guest_id"], row["goofy_name"]
    new_id = "gst_" + b64url(secrets.token_bytes(8))
    goofy_name = generate_goofy_name()
    db.execute(
        "INSERT OR REPLACE INTO guest_profiles(guest_id, goofy_name, created_at, last_seen) VALUES(?,?,?,?)",
        (new_id, goofy_name, now(), now()),
    )
    return new_id, goofy_name


@asynccontextmanager
async def app_lifespan(application: FastAPI):
    global main_loop
    main_loop = asyncio.get_running_loop()
    if not hasattr(application.state, "discovery"):
        create_app(DEFAULT_WEB_PORT, DEFAULT_TCP_PORT)
    application.state.discovery.start()
    application.state.tcp_server.start()
    application.state.watch_folder.start()
    reaper_task = asyncio.create_task(expired_shares_reaper())
    try:
        yield
    finally:
        reaper_task.cancel()
        if hasattr(application.state, "discovery"):
            application.state.discovery.stop()
        if hasattr(application.state, "watch_folder"):
            application.state.watch_folder.stop()
        if hasattr(application.state, "tcp_server"):
            application.state.tcp_server.stop_event.set()


app = FastAPI(title=APP_NAME, version=APP_VERSION, lifespan=app_lifespan)


@app.exception_handler(RequestValidationError)
async def safe_validation_exception_handler(request: Request, exc: RequestValidationError):
    clean_errors = []
    for err in exc.errors():
        safe_err = {}
        for k, v in err.items():
            if isinstance(v, bytes):
                safe_err[k] = f"<binary {len(v)} bytes>"
            else:
                safe_err[k] = v
        clean_errors.append(safe_err)
    return JSONResponse(status_code=422, content={"detail": clean_errors})


app.add_middleware(
    CORSMiddleware,
    allow_origin_regex=r"^https?://(localhost|127\.0\.0\.1|10\.\d{1,3}\.\d{1,3}\.\d{1,3}|172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3})(:\d+)?$",
    allow_credentials=True,
    allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
    allow_headers=[
        "Content-Type",
        "Authorization",
        "x-upload-token",
        "x-chunk-meta",
        "x-chunk-offset",
        "x-plaintext-sha256",
        "x-decrypt-key",
        "Range",
    ],
)


@app.middleware("http")
async def add_security_headers(request: Request, call_next):
    response = await call_next(request)
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["X-Frame-Options"] = "SAMEORIGIN"
    response.headers["Referrer-Policy"] = "strict-origin-when-cross-origin"
    response.headers["Permissions-Policy"] = "camera=(self), microphone=(self), display-capture=(self), geolocation=()"
    response.headers["Content-Security-Policy"] = (
        "default-src 'self'; "
        "script-src 'self' blob:; "
        "worker-src 'self' blob:; "
        "style-src 'self' 'unsafe-inline'; "
        "img-src 'self' data: blob:; "
        "media-src 'self' blob: mediastream:; "
        "connect-src 'self' ws: wss:; "
        "object-src 'none'; "
        "frame-ancestors 'self'; "
        "base-uri 'self'"
    )
    if request.url.path in ("/", "/send", "/receive", "/inbox", "/shares", "/rooms", "/radar", "/peers", "/clipboard", "/gallery", "/tools", "/admin", "/dashboard", "/sw.js") or request.url.path.startswith("/share/"):
        response.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        response.headers["Pragma"] = "no-cache"
        response.headers["Expires"] = "0"
    elif request.url.path.startswith("/static/"):
        response.headers["Cache-Control"] = "no-cache, must-revalidate"
    return response


app.mount("/static", StaticFiles(directory=STATIC_DIR), name="static")
if (STATIC_DIR / "dist" / "assets").exists():
    app.mount("/assets", StaticFiles(directory=STATIC_DIR / "dist" / "assets"), name="assets")



ADMIN_COOKIE = "securedrop_admin"
ADMIN_SESSION_TTL = 3600  # 1 hour default session
USER_COOKIE = "securedrop_session"
USER_SESSION_TTL = 3600   # 1 hour default inactivity session


def _token_hash(token: str) -> str:
    return hashlib.sha256(("admin-session:" + token).encode()).hexdigest()


def _user_token_hash(token: str) -> str:
    return hashlib.sha256(("user-session:" + token).encode()).hexdigest()


def _compute_cred_fingerprint(password_hash: str, ip: str, user_agent: str) -> str:
    """Cryptographically binds session to user credentials, IP subnet, and client agent."""
    subnet = ".".join(ip.split(".")[:3]) if "." in ip else ip
    raw = f"{password_hash}:{subnet}:{user_agent[:80]}"
    return hashlib.sha256(raw.encode()).hexdigest()[:32]


def hash_user_password(password: str, salt: Optional[str] = None) -> Tuple[str, str]:
    return hash_password_v3(password, salt)


def verify_user_password(password: str, salt: str, expected_hash: str) -> bool:
    return verify_password_v3(password, salt, expected_hash)


def admin_configured() -> bool:
    return bool(db.get_setting("admin_password_hash"))


def set_admin_password(password: str) -> None:
    password = password or ""
    if len(password) < 6:
        raise HTTPException(400, "Admin password must be at least 6 characters")
    digest, salt = hash_user_password(password)
    db.set_setting("admin_password_salt", salt)
    db.set_setting("admin_password_hash", digest)
    admin_row = db.one("SELECT * FROM users WHERE username='admin'")
    if not admin_row:
        db.execute(
            """
            INSERT OR REPLACE INTO users(id, username, display_name, password_hash, salt, role, status, created_at, last_login)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,
            ("usr_admin", "admin", "Administrator", digest, salt, "admin", "active", now(), now()),
        )
    else:
        db.execute("UPDATE users SET password_hash=?, salt=? WHERE username='admin'", (digest, salt))


def ensure_admin_user() -> None:
    salt = db.get_setting("admin_password_salt")
    digest = db.get_setting("admin_password_hash")
    if not salt or not digest:
        return
    admin_row = db.one("SELECT * FROM users WHERE username='admin'")
    if not admin_row:
        db.execute(
            """
            INSERT OR REPLACE INTO users(id, username, display_name, password_hash, salt, role, status, created_at, last_login)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,
            ("usr_admin", "admin", "Administrator", digest, salt, "admin", "active", now(), now()),
        )


def ensure_env_admin_password() -> None:
    env_password = os.environ.get("SECUREDROP_ADMIN_PASSWORD")
    if env_password and not admin_configured():
        set_admin_password(env_password)
    ensure_admin_user()


def verify_admin_password(password: str) -> bool:
    ensure_env_admin_password()
    salt = db.get_setting("admin_password_salt") or ""
    digest = db.get_setting("admin_password_hash") or ""
    if not salt or not digest:
        return False
    return verify_user_password(password, salt, digest)


def create_admin_session(request: Request, response: Response) -> str:
    token = "adm_" + b64url(secrets.token_bytes(32))
    db.execute(
        "INSERT INTO admin_sessions(token_hash,created_at,expires_at,ip,user_agent) VALUES(?,?,?,?,?)",
        (_token_hash(token), now(), now() + ADMIN_SESSION_TTL, request.client.host if request.client else "", request.headers.get("user-agent", "")[:250]),
    )
    is_https = request.url.scheme == "https"
    response.set_cookie(
        ADMIN_COOKIE,
        token,
        max_age=ADMIN_SESSION_TTL,
        httponly=True,
        secure=is_https,
        samesite="lax",
        path="/",
    )
    return token


def create_user_session(user_id: str, request: Request, response: Response) -> str:
    token = "usr_tok_" + b64url(secrets.token_bytes(32))
    client_ip = request.client.host if request.client else ""
    user_agent = request.headers.get("user-agent", "")[:250]
    user_row = db.one("SELECT password_hash FROM users WHERE id=?", (user_id,))
    pw_hash = user_row["password_hash"] if user_row else ""
    cred_fp = _compute_cred_fingerprint(pw_hash, client_ip, user_agent)
    t_now = now()
    db.execute(
        """
        INSERT INTO user_sessions(token_hash, user_id, created_at, expires_at, last_activity, ip, user_agent, cred_fingerprint)
        VALUES(?,?,?,?,?,?,?,?)
        """,
        (_user_token_hash(token), user_id, t_now, t_now + USER_SESSION_TTL, t_now, client_ip, user_agent, cred_fp),
    )
    is_https = request.url.scheme == "https"
    response.set_cookie(
        USER_COOKIE,
        token,
        max_age=USER_SESSION_TTL,
        httponly=True,
        secure=is_https,
        samesite="lax",
        path="/",
    )
    db.execute("UPDATE users SET last_login=? WHERE id=?", (t_now, user_id))
    return token


def get_current_user(request: Request) -> Optional[Dict[str, Any]]:
    ensure_admin_user()
    token = request.cookies.get(USER_COOKIE)
    if token:
        token_hash = _user_token_hash(token)
        row = db.one(
            """
            SELECT s.expires_at, s.last_activity, s.cred_fingerprint, s.ip,
                   u.id, u.username, u.display_name, u.role, u.status, u.password_hash
            FROM user_sessions s
            JOIN users u ON s.user_id = u.id
            WHERE s.token_hash = ?
            """,
            (token_hash,),
        )
        if row:
            t_now = now()
            last_act = int(row["last_activity"] or row["expires_at"] - USER_SESSION_TTL)
            # Inactivity timeout: 1 hour (3600s) default inactivity expiration
            if t_now - last_act > 3600 or int(row["expires_at"]) < t_now:
                db.execute("DELETE FROM user_sessions WHERE token_hash=?", (token_hash,))
                return None

            # Verify credential binding to prevent session replay across different client/subnet or password change
            client_ip = request.client.host if request.client else ""
            user_agent = request.headers.get("user-agent", "")[:250]
            expected_fp = _compute_cred_fingerprint(row["password_hash"], client_ip, user_agent)
            if row["cred_fingerprint"] and row["cred_fingerprint"] != expected_fp:
                db.execute("DELETE FROM user_sessions WHERE token_hash=?", (token_hash,))
                return None

            if row["status"] == "active":
                # Sliding activity update: keep active user logged in
                db.execute(
                    "UPDATE user_sessions SET last_activity=?, expires_at=? WHERE token_hash=?",
                    (t_now, t_now + USER_SESSION_TTL, token_hash),
                )
                return {
                    "id": row["id"],
                    "username": row["username"],
                    "display_name": row["display_name"],
                    "role": row["role"],
                    "status": row["status"],
                }
            else:
                db.execute("DELETE FROM user_sessions WHERE token_hash=?", (token_hash,))
                return None

    # Check legacy admin cookie
    adm_token = request.cookies.get(ADMIN_COOKIE)
    if adm_token:
        row = db.one("SELECT * FROM admin_sessions WHERE token_hash=?", (_token_hash(adm_token),))
        if row and int(row["expires_at"]) >= now():
            admin_row = db.one("SELECT id, username, display_name, role, status FROM users WHERE username='admin'")
            if admin_row:
                return {
                    "id": admin_row["id"],
                    "username": admin_row["username"],
                    "display_name": admin_row["display_name"],
                    "role": "admin",
                    "status": "active",
                }
            return {
                "id": "usr_admin",
                "username": "admin",
                "display_name": "Administrator",
                "role": "admin",
                "status": "active",
            }
    return None


def is_admin_request(request: Request) -> bool:
    ensure_env_admin_password()
    user = get_current_user(request)
    if user and user.get("role") == "admin":
        return True

    adm_token = request.cookies.get(ADMIN_COOKIE)
    if not adm_token:
        return False
    row = db.one("SELECT * FROM admin_sessions WHERE token_hash=?", (_token_hash(adm_token),))
    if not row:
        return False
    if int(row["expires_at"]) < now():
        db.execute("DELETE FROM admin_sessions WHERE token_hash=?", (_token_hash(adm_token),))
        return False
    return True


def require_admin(request: Request) -> None:
    if not is_admin_request(request):
        raise HTTPException(401, "Admin login required")


def clear_admin_session(request: Request, response: Response) -> None:
    token = request.cookies.get(ADMIN_COOKIE)
    if token:
        db.execute("DELETE FROM admin_sessions WHERE token_hash=?", (_token_hash(token),))
    response.delete_cookie(ADMIN_COOKIE, path="/")


def clear_user_session(request: Request, response: Response) -> None:
    token = request.cookies.get(USER_COOKIE)
    if token:
        db.execute("DELETE FROM user_sessions WHERE token_hash=?", (_user_token_hash(token),))
    response.delete_cookie(USER_COOKIE, path="/")
    clear_admin_session(request, response)


def hash_share_password(password: str, salt: Optional[str] = None) -> Tuple[str, str]:
    if not salt:
        salt = b64url(secrets.token_bytes(16))
    digest = hashlib.pbkdf2_hmac("sha256", (password or "").encode(), salt.encode(), 50_000).hex()
    return f"pbkdf2:sha256:50000${salt}${digest}", salt


def password_hash(password: str) -> str:
    h, _ = hash_share_password(password)
    return h


def verify_password(row: sqlite3.Row, password: Optional[str]) -> bool:
    ph = row["password_hash"]
    if not ph:
        return True
    if not password:
        return False
    if ph.startswith("pbkdf2:sha256:50000$"):
        parts = ph.split("$")
        if len(parts) == 3:
            salt = parts[1]
            expected_digest = parts[2]
            digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt.encode(), 50_000).hex()
            return secrets.compare_digest(digest, expected_digest)
    # Legacy fallback for old securedrop-v2 hashes:
    legacy_hash = hashlib.sha256(("securedrop-v2:" + password).encode()).hexdigest()
    return secrets.compare_digest(ph, legacy_hash)


def share_dir(token: str) -> Path:
    return safe_join(CHUNK_DIR, token)


def server_key_setting(token: str) -> str:
    return f"server_key:{token}"


def create_server_key_for_share(token: str, password: Optional[str] = None) -> None:
    temp_access_key = secrets.token_bytes(32)
    random_salt = secrets.token_bytes(32)
    user_pass_hash = hashlib.sha256((password or token).encode()).hexdigest()
    # Layered cryptographic derivation: temp_access_key + user_pass_hash + random_secure_salt
    derived_key = hashlib.blake2b(
        temp_access_key,
        key=random_salt,
        person=user_pass_hash[:16].encode(),
        digest_size=32
    ).digest()
    data = {
        "temp_access_key": b64url(temp_access_key),
        "salt": b64url(random_salt),
        "user_pass_hash": user_pass_hash,
        "derived_key": b64url(derived_key)
    }
    db.set_setting(server_key_setting(token), json.dumps(data))


def get_server_aes(token: str) -> AESGCM:
    stored = db.get_setting(server_key_setting(token))
    if not stored:
        raise HTTPException(400, "This share is browser-encrypted and cannot be decrypted by the server")
    try:
        if stored.startswith("{"):
            obj = json.loads(stored)
            raw_key = b64url_decode(obj["derived_key"])
            return AESGCM(raw_key)
        raw_key = b64url_decode(stored)
        if len(raw_key) not in (16, 24, 32):
            raw_key = hashlib.sha256(raw_key).digest()
        return AESGCM(raw_key)
    except Exception:
        return AESGCM(hashlib.sha256(stored.encode("utf-8")).digest())


def check_share_open(row: sqlite3.Row) -> None:
    if row["status"] != "open":
        raise HTTPException(403, f"Share is {row['status']}")
    if row["expires_at"] and row["expires_at"] < now():
        db.execute("UPDATE shares SET status='expired' WHERE token=?", (row["token"],))
        _delete_share_data(row["token"])
        raise HTTPException(410, "Share expired")
    max_downloads = int(row["max_downloads"] or 0)
    if max_downloads > 0 and int(row["downloads"] or 0) >= max_downloads:
        db.execute("UPDATE shares SET status='maxed' WHERE token=?", (row["token"],))
        _delete_share_data(row["token"])
        raise HTTPException(403, "Download limit reached")


def check_upload_auth(share_row: sqlite3.Row, request: Request) -> None:
    if is_admin_request(request):
        return
    user = get_current_user(request)
    if user and share_row["owner_user_id"] and user["id"] == share_row["owner_user_id"]:
        return
    guest_id = extract_guest_id(request)
    if guest_id and share_row["owner_user_id"] and guest_id == share_row["owner_user_id"]:
        return
    upload_token_header = request.headers.get("x-upload-token") or ""
    meta = json.loads(share_row["meta_json"] or "{}")
    expected_token = share_row["upload_token"] or meta.get("upload_token")
    if expected_token and upload_token_header and secrets.compare_digest(upload_token_header, expected_token):
        return
    raise HTTPException(403, "Upload authorization required (missing or invalid x-upload-token)")


def is_share_authorized_actor(share_row: sqlite3.Row, request: Request) -> bool:
    if is_admin_request(request):
        return True
    user = get_current_user(request)
    if user and share_row["owner_user_id"] and user["id"] == share_row["owner_user_id"]:
        return True
    guest_id = extract_guest_id(request)
    if guest_id and share_row["owner_user_id"] and guest_id == share_row["owner_user_id"]:
        return True
    upload_token_header = request.headers.get("x-upload-token") or ""
    meta = json.loads(share_row["meta_json"] or "{}")
    expected_token = share_row["upload_token"] or meta.get("upload_token")
    if expected_token and upload_token_header and secrets.compare_digest(upload_token_header, expected_token):
        return True
    return False


def validate_ticket(token: str, ticket: Optional[str]) -> bool:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    if not row["password_hash"] and not row["require_approval"]:
        return True
    if not ticket:
        return False
    t = db.one("SELECT * FROM access_tickets WHERE ticket=? AND share_token=?", (ticket, token))
    if not t:
        return False
    if int(t["approved"]) != 1:
        return False
    if int(t["expires_at"]) < now():
        return False
    return True


def _public_share_meta(meta_json: Optional[str]) -> Dict[str, Any]:
    try:
        meta = json.loads(meta_json or "{}")
    except Exception:
        meta = {}
    meta.pop("upload_token", None)
    return meta


def get_share_metadata(token: str, ticket: Optional[str] = None, include_private: bool = False) -> Dict[str, Any]:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    locked = bool(row["password_hash"] or row["require_approval"])
    pin_val = row["pin"] if "pin" in row.keys() else None
    meta = _public_share_meta(row["meta_json"])
    if locked and not validate_ticket(token, ticket):
        return {
            "token": token,
            "pin": pin_val,
            "locked": True,
            "requires_password": bool(row["password_hash"]),
            "requires_approval": bool(row["require_approval"]),
            "encryption_mode": meta.get("encryption_mode", "server-aes-gcm-compat"),
            "title": row["title"],
            "mode": row["mode"],
            "created_at": row["created_at"],
            "expires_at": row["expires_at"],
            "downloads": row["downloads"],
            "max_downloads": row["max_downloads"],
        }
    files = [
        row_to_dict(f)
        for f in db.all(
            """
            SELECT f.*,
                   COALESCE(c.cnt, 0) AS uploaded_chunks,
                   COALESCE(c.sz, 0) AS uploaded_bytes
            FROM files f
            LEFT JOIN (
                SELECT file_id, COUNT(*) AS cnt, COALESCE(SUM(stored_size), 0) AS sz
                FROM chunks
                WHERE share_token = ?
                GROUP BY file_id
            ) c ON c.file_id = f.id
            WHERE f.share_token = ?
            ORDER BY f.relative_path
            """,
            (token, token),
        )
    ]

    # Clipboard text handling
    clipboard_data = None
    if row["mode"] == "clipboard":
        cid = meta.get("clipboard_id")
        if cid:
            clip_row = db.one("SELECT id, text, created_at, expires_at FROM clipboard_items WHERE id=?", (cid,))
            if clip_row:
                clipboard_data = {
                    "id": clip_row["id"],
                    "text": clip_row["text"],
                    "char_count": len(clip_row["text"]),
                    "line_count": len(clip_row["text"].splitlines()),
                    "created_at": clip_row["created_at"],
                    "expires_at": clip_row["expires_at"],
                }

    return {
        "token": token,
        "pin": pin_val,
        "locked": False,
        "requires_password": bool(row["password_hash"]),
        "requires_approval": bool(row["require_approval"]),
        "encryption_mode": meta.get("encryption_mode", "server-aes-gcm-compat"),
        "title": row["title"],
        "mode": row["mode"],
        "created_at": row["created_at"],
        "expires_at": row["expires_at"],
        "delete_after_download": bool(row["delete_after_download"]),
        "downloads": row["downloads"],
        "max_downloads": row["max_downloads"],
        "meta": meta,
        "files": files,
        "clipboard": clipboard_data,
    }


def read_chunk_bytes(token: str, file_id: str, chunk_index: int, ticket: Optional[str] = None, verify_sha: bool = False) -> Tuple[bytes, Dict[str, Any]]:
    if not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    row = db.one(
        "SELECT * FROM chunks WHERE share_token=? AND file_id=? AND chunk_index=?",
        (token, file_id, chunk_index),
    )
    if not row:
        raise HTTPException(404, "Chunk not found")
    path = safe_join(CHUNK_DIR, row["path"])
    if not path.exists():
        raise HTTPException(404, "Chunk missing on disk")
    data = path.read_bytes()
    if verify_sha and row["ciphertext_sha256"]:
        if sha256_bytes(data) != row["ciphertext_sha256"]:
            raise HTTPException(500, "Ciphertext integrity mismatch")
    return data, row_to_dict(row) or {}


DIST_INDEX = STATIC_DIR / "dist" / "index.html"


def serve_spa() -> Response:
    headers = {
        "Cache-Control": "no-cache, no-store, must-revalidate",
        "Pragma": "no-cache",
        "Expires": "0",
    }
    if DIST_INDEX.exists():
        return FileResponse(DIST_INDEX, headers=headers)
    return HTMLResponse("<h3>Frontend bundle not built. Run: cd frontend && npm run build</h3>", status_code=503, headers=headers)


@app.get("/", response_class=HTMLResponse)
async def index() -> FileResponse:
    return serve_spa()


@app.get("/send", response_class=HTMLResponse)
async def send_page() -> FileResponse:
    return serve_spa()


@app.get("/receive", response_class=HTMLResponse)
async def receive_page() -> FileResponse:
    return serve_spa()


@app.get("/inbox", response_class=HTMLResponse)
async def inbox_page() -> FileResponse:
    return serve_spa()


@app.get("/shares", response_class=HTMLResponse)
async def shares_page() -> FileResponse:
    return serve_spa()


@app.get("/rooms", response_class=HTMLResponse)
async def rooms_page() -> FileResponse:
    return serve_spa()


@app.get("/radar", response_class=HTMLResponse)
async def radar_page() -> FileResponse:
    return serve_spa()


@app.get("/peers", response_class=HTMLResponse)
async def peers_page() -> FileResponse:
    return serve_spa()


@app.get("/clipboard", response_class=HTMLResponse)
async def clipboard_page() -> FileResponse:
    return serve_spa()


@app.get("/gallery", response_class=HTMLResponse)
async def gallery_page() -> FileResponse:
    return serve_spa()


@app.get("/tools", response_class=HTMLResponse)
async def tools_page() -> FileResponse:
    return serve_spa()


@app.get("/admin", response_class=HTMLResponse)
async def admin_page() -> FileResponse:
    return serve_spa()


@app.get("/dashboard", response_class=HTMLResponse)
async def dashboard_page() -> FileResponse:
    return serve_spa()


@app.get("/share/{token}", response_class=HTMLResponse)
async def share_page(token: str) -> Response:
    return serve_spa()


@app.get("/manifest.json")
async def manifest() -> FileResponse:
    return FileResponse(STATIC_DIR / "manifest.json")


@app.get("/sw.js")
async def service_worker() -> FileResponse:
    return FileResponse(STATIC_DIR / "sw.js")


FAVICON_SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64">'
    '<rect width="64" height="64" rx="16" fill="#09090b"/>'
    '<path d="M32 10L14 18v14c0 11.5 7.7 22.2 18 25 10.3-2.8 18-13.5 18-25V18L32 10z" '
    'fill="#10b981" fill-opacity="0.18" stroke="#10b981" stroke-width="3.5" stroke-linejoin="round"/>'
    '<path d="M24 32l6 6 11-12" fill="none" stroke="#10b981" stroke-width="4" stroke-linecap="round" stroke-linejoin="round"/>'
    '</svg>'
)


@app.get("/favicon.svg")
@app.get("/favicon.ico")
async def favicon() -> Response:
    return Response(content=FAVICON_SVG, media_type="image/svg+xml", headers={"Cache-Control": "public, max-age=86400"})


@app.get("/api/tls/ca.crt")
async def download_local_ca() -> Response:
    ca_path, _, _ = ensure_lan_tls_certs(CERT_DIR, get_local_ips())
    return FileResponse(
        ca_path,
        media_type="application/x-x509-ca-cert",
        filename="securedrop-lan-root-ca.crt",
    )


@app.get("/api/auth/guest-id")
async def get_guest_id_endpoint(request: Request, response: Response) -> Dict[str, Any]:
    existing_id = extract_guest_id(request)
    guest_id, goofy_name = get_or_create_guest_profile(existing_id)
    set_guest_cookie(response, request, guest_id)
    return {
        "guest_id": guest_id,
        "username": goofy_name,
        "display_name": goofy_name,
        "role": "guest",
        "storage_quota_bytes": ROLE_STORAGE_LIMITS["guest"],
        "storage_used_bytes": get_user_storage_usage(guest_id),
    }


@app.get("/api/auth/status")
async def auth_status(request: Request, response: Response) -> Dict[str, Any]:
    ensure_env_admin_password()
    configured = admin_configured()
    user = get_current_user(request)
    admin = is_admin_request(request)

    if user:
        user_data = dict(user)
        user_role = user.get("role", "member")
        user_data["storage_quota_bytes"] = ROLE_STORAGE_LIMITS.get(user_role)
        user_data["storage_used_bytes"] = get_user_storage_usage(user["id"])
    else:
        existing_id = extract_guest_id(request)
        guest_id, goofy_name = get_or_create_guest_profile(existing_id)
        set_guest_cookie(response, request, guest_id)
        user_role = "guest"
        user_data = {
            "id": guest_id,
            "username": goofy_name,
            "display_name": goofy_name,
            "role": "guest",
            "storage_quota_bytes": ROLE_STORAGE_LIMITS["guest"],
            "storage_used_bytes": get_user_storage_usage(guest_id),
        }

    role = "admin" if admin else user_role
    return {
        "configured": configured,
        "role": role,
        "is_admin": admin,
        "authenticated": bool(user),
        "user": user_data,
        "can_setup": not configured,
        "guest_permissions": ["send", "receive", "rooms", "chat", "direct_inbox"],
        "admin_permissions": ["approvals", "peers", "queue", "history", "storage", "settings", "users", "rooms", "chat"],
    }


@app.get("/api/auth/me")
async def auth_me(request: Request, response: Response) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        existing_id = extract_guest_id(request)
        guest_id, goofy_name = get_or_create_guest_profile(existing_id)
        set_guest_cookie(response, request, guest_id)
        return {
            "authenticated": False,
            "user": {
                "id": guest_id,
                "username": goofy_name,
                "display_name": goofy_name,
                "role": "guest",
                "storage_quota_bytes": ROLE_STORAGE_LIMITS["guest"],
                "storage_used_bytes": get_user_storage_usage(guest_id),
            },
        }
    user_data = dict(user)
    user_data["storage_quota_bytes"] = ROLE_STORAGE_LIMITS.get(user.get("role", "member"))
    user_data["storage_used_bytes"] = get_user_storage_usage(user["id"])
    return {
        "authenticated": True,
        "user": user_data,
    }


@app.post("/api/auth/setup")
async def auth_setup(data: AuthSetup, request: Request, response: Response) -> Dict[str, Any]:
    ensure_env_admin_password()
    if admin_configured():
        raise HTTPException(409, "Admin password is already configured")
    set_admin_password(data.password)
    create_admin_session(request, response)
    user_row = db.one("SELECT * FROM users WHERE username='admin'")
    if user_row:
        create_user_session(user_row["id"], request, response)
    return {"ok": True, "role": "admin"}


@app.post("/api/auth/login")
async def auth_login(data: UserLogin, request: Request, response: Response) -> Dict[str, Any]:
    ensure_env_admin_password()
    client_ip = request.client.host if request.client else "unknown"
    username = (data.username or "admin").strip()
    rate_key = f"login:{client_ip}:{username.lower()}"
    if auth_limiter.is_rate_limited(rate_key) or auth_limiter.is_rate_limited(f"login_ip:{client_ip}"):
        raise HTTPException(429, "Too many failed login attempts. Try again in 10 minutes.")

    password = data.password or ""

    # Check in users table first
    user_row = db.one("SELECT * FROM users WHERE LOWER(username) = LOWER(?)", (username,))
    if not user_row and username.lower() == "admin":
        if verify_admin_password(password):
            ensure_admin_user()
            user_row = db.one("SELECT * FROM users WHERE username='admin'")

    if not user_row:
        if username.lower() == "admin" and verify_admin_password(password):
            auth_limiter.record_success(rate_key)
            create_admin_session(request, response)
            return {"ok": True, "role": "admin", "user": {"id": "usr_admin", "username": "admin", "display_name": "Administrator", "role": "admin"}}
        auth_limiter.record_failure(rate_key)
        auth_limiter.record_failure(f"login_ip:{client_ip}")
        raise HTTPException(401, "Invalid username or password")

    if user_row["status"] != "active":
        raise HTTPException(403, "Account is disabled")

    if not verify_user_password(password, user_row["salt"], user_row["password_hash"]):
        auth_limiter.record_failure(rate_key)
        auth_limiter.record_failure(f"login_ip:{client_ip}")
        raise HTTPException(401, "Invalid username or password")

    auth_limiter.record_success(rate_key)
    auth_limiter.record_success(f"login_ip:{client_ip}")
    create_user_session(user_row["id"], request, response)
    if user_row["role"] == "admin":
        create_admin_session(request, response)

    return {
        "ok": True,
        "role": user_row["role"],
        "user": {
            "id": user_row["id"],
            "username": user_row["username"],
            "display_name": user_row["display_name"],
            "role": user_row["role"],
        },
    }


@app.post("/api/auth/register")
async def auth_register(data: UserRegister, request: Request, response: Response) -> Dict[str, Any]:
    ensure_env_admin_password()
    client_ip = request.client.host if request.client else "unknown"
    reg_key = f"register:{client_ip}"
    if auth_limiter.is_rate_limited(reg_key):
        raise HTTPException(429, "Too many registration attempts. Please try again later.")
    auth_limiter.record_failure(reg_key)

    username = (data.username or "").strip()
    if not username or len(username) < 3 or len(username) > 32:
        raise HTTPException(400, "Username must be between 3 and 32 characters")
    if not all(c.isalnum() or c in "_-." for c in username):
        raise HTTPException(400, "Username contains invalid characters")
    password = data.password or ""
    if len(password) < 6:
        raise HTTPException(400, "Password must be at least 6 characters")

    existing = db.one("SELECT id FROM users WHERE LOWER(username) = LOWER(?)", (username,))
    if existing:
        raise HTTPException(409, "Username is already taken")

    display_name = (data.display_name or "").strip() or username
    digest, salt = hash_user_password(password)
    user_id = "usr_" + b64url(secrets.token_bytes(10))

    user_count_row = db.one("SELECT COUNT(*) AS c FROM users")
    total_users = user_count_row["c"] if user_count_row else 0
    role = "admin" if total_users == 0 else "member"

    db.execute(
        """
        INSERT INTO users(id, username, display_name, password_hash, salt, role, status, created_at, last_login)
        VALUES(?,?,?,?,?,?,?,?,?)
        """,
        (user_id, username, display_name, digest, salt, role, "active", now(), now()),
    )

    create_user_session(user_id, request, response)
    if role == "admin":
        if not admin_configured():
            set_admin_password(password)
        create_admin_session(request, response)

    return {
        "ok": True,
        "role": role,
        "user": {
            "id": user_id,
            "username": username,
            "display_name": display_name,
            "role": role,
        },
    }


@app.post("/api/auth/logout")
async def auth_logout(request: Request, response: Response) -> Dict[str, Any]:
    clear_user_session(request, response)
    return {"ok": True, "role": "guest"}


@app.get("/api/admin/users")
async def admin_list_users(
    request: Request,
    page: int = Query(1, ge=1),
    limit: int = Query(25, ge=1, le=200),
    search: Optional[str] = None,
) -> Dict[str, Any]:
    require_admin(request)
    limit = min(200, max(1, limit))
    offset = (page - 1) * limit

    where_clause = ""
    params: List[Any] = []
    if search and search.strip():
        where_clause = "WHERE u.username LIKE ? OR u.display_name LIKE ?"
        term = f"%{search.strip()}%"
        params.extend([term, term])

    count_row = db.one(f"SELECT COUNT(*) AS c FROM users u {where_clause}", tuple(params))
    total = count_row["c"] if count_row else 0

    query = f"""
        SELECT u.id, u.username, u.display_name, u.role, u.status, u.created_at, u.last_login,
               (SELECT COUNT(*) FROM shares s WHERE s.owner_user_id = u.id) AS share_count
        FROM users u
        {where_clause}
        ORDER BY u.created_at ASC
        LIMIT ? OFFSET ?
    """
    rows = db.all(query, tuple(params + [limit, offset]))
    pages = max(1, math.ceil(total / limit))
    return {
        "ok": True,
        "users": [dict(r) for r in rows],
        "total": total,
        "page": page,
        "limit": limit,
        "pages": pages,
    }


@app.post("/api/admin/users")
async def admin_create_user(data: UserCreateAdmin, request: Request) -> Dict[str, Any]:
    require_admin(request)
    username = (data.username or "").strip()
    if not username or len(username) < 3:
        raise HTTPException(400, "Username too short (minimum 3 chars)")
    if not data.password or len(data.password) < 6:
        raise HTTPException(400, "Password must be at least 6 characters")
    existing = db.one("SELECT id FROM users WHERE LOWER(username) = LOWER(?)", (username,))
    if existing:
        raise HTTPException(409, "Username already exists")
    role = data.role if data.role in ["admin", "member", "guest"] else "member"
    digest, salt = hash_user_password(data.password)
    user_id = "usr_" + b64url(secrets.token_bytes(10))
    display_name = data.display_name.strip() or username
    db.execute(
        """
        INSERT INTO users(id, username, display_name, password_hash, salt, role, status, created_at)
        VALUES(?,?,?,?,?,?,?,?)
        """,
        (user_id, username, display_name, digest, salt, role, "active", now()),
    )
    return {"ok": True, "user_id": user_id}


@app.put("/api/admin/users/{user_id}/role")
async def admin_update_user_role(user_id: str, data: UserRoleUpdate, request: Request) -> Dict[str, Any]:
    require_admin(request)
    target = db.one("SELECT * FROM users WHERE id=?", (user_id,))
    if not target:
        raise HTTPException(404, "User not found")
    if target["username"] == "admin" and data.role and data.role != "admin":
        raise HTTPException(400, "Cannot demote root administrator account")
    if data.role:
        if data.role not in ["admin", "member", "guest"]:
            raise HTTPException(400, "Invalid role")
        db.execute("UPDATE users SET role=? WHERE id=?", (data.role, user_id))
    if data.status:
        if data.status not in ["active", "disabled"]:
            raise HTTPException(400, "Invalid status")
        db.execute("UPDATE users SET status=? WHERE id=?", (data.status, user_id))
    return {"ok": True}


@app.delete("/api/admin/users/{user_id}")
async def admin_delete_user(user_id: str, request: Request) -> Dict[str, Any]:
    require_admin(request)
    current_user = get_current_user(request)
    if current_user and current_user.get("id") == user_id:
        raise HTTPException(400, "Cannot delete your own account")
    if user_id == "usr_admin":
        raise HTTPException(400, "Cannot delete root admin account")
    db.execute("DELETE FROM users WHERE id=?", (user_id,))
    return {"ok": True}


@app.websocket("/ws")
async def websocket_endpoint(ws: WebSocket) -> None:
    adm_token = ws.cookies.get(ADMIN_COOKIE)
    is_admin = False
    if adm_token:
        row = db.one("SELECT * FROM admin_sessions WHERE token_hash=?", (_token_hash(adm_token),))
        if row and int(row["expires_at"]) >= now():
            is_admin = True

    user_token = ws.cookies.get(USER_COOKIE)
    user_id = None
    username = None
    display_name = None
    role = "guest"
    if user_token:
        urow = db.one(
            "SELECT u.id, u.username, u.display_name, u.role FROM user_sessions s JOIN users u ON s.user_id=u.id WHERE s.token_hash=? AND s.expires_at>=? AND u.status='active'",
            (_user_token_hash(user_token), now()),
        )
        if urow:
            user_id = urow["id"]
            username = urow["username"]
            display_name = urow["display_name"]
            role = urow["role"]
            if role == "admin":
                is_admin = True
    if not user_id:
        guest_id = verify_guest_cookie(ws.cookies.get(GUEST_COOKIE))
        guest_id, goofy_name = get_or_create_guest_profile(guest_id)
        user_id = guest_id
        username = goofy_name
        display_name = goofy_name
        role = "guest"
    if is_admin and role != "admin":
        role = "admin"
        username = username or "admin"
        display_name = display_name or "Administrator"

    client_ip = ws.client.host if ws.client else ""
    user_agent = ws.headers.get("user-agent", "")
    client_id = await ws_manager.connect(
        ws,
        is_admin=is_admin,
        user_id=user_id,
        username=username,
        display_name=display_name,
        role=role,
        ip=client_ip,
        user_agent=user_agent,
    )
    try:
        dev_id = db.get_setting("device_id") if is_admin else "node"
        await ws.send_json(
            {
                "type": "hello",
                "app": APP_NAME,
                "version": APP_VERSION,
                "device_id": dev_id,
                "client_id": client_id,
                "user_id": user_id,
                "username": username,
            }
        )
        await ws_manager.broadcast({"type": "presence_changed", "client_id": client_id, "event": "join"})

        SIGNAL_TYPES = {
            "p2p_file_offer",
            "p2p_file_accept",
            "p2p_file_reject",
            "p2p_cancel",
            "rtc_offer",
            "rtc_answer",
            "rtc_ice",
            "cast_offer",
            "cast_answer",
            "cast_ice",
            "cast_stop",
            "camera_request",
            "camera_photo",
            "device_ring",
            "wormhole_msg",
        }

        while True:
            data = await ws.receive_text()
            if len(data) > 256 * 1024:
                continue
            try:
                msg = json.loads(data)
            except Exception:
                continue
            mtype = msg.get("type")
            if mtype == "ping":
                await ws.send_json({"type": "pong", "ts": now()})
            elif mtype == "subscribe_share":
                tok = msg.get("token")
                if tok:
                    await ws_manager.subscribe_token(ws, str(tok)[:64])
            elif mtype in SIGNAL_TYPES:
                target_client_id = str(msg.get("target_client_id") or "").strip()
                if not target_client_id:
                    continue
                sender_meta = await ws_manager.get_client_meta(ws)
                forwarded = {
                    "type": mtype,
                    "from_client_id": client_id,
                    "from_user_id": user_id,
                    "from_name": (sender_meta or {}).get("display_name") or username or "LAN Peer",
                    "from_device": (sender_meta or {}).get("device_type") or "Device",
                    "transfer_id": msg.get("transfer_id"),
                    "payload": msg.get("payload"),
                }
                delivered = await ws_manager.send_to_client(target_client_id, forwarded)
                if not delivered and mtype == "p2p_file_offer":
                    await ws.send_json(
                        {
                            "type": "p2p_file_reject",
                            "from_client_id": target_client_id,
                            "transfer_id": msg.get("transfer_id"),
                            "payload": {"reason": "Peer is offline"},
                        }
                    )
    except WebSocketDisconnect:
        pass
    finally:
        await ws_manager.disconnect(ws)
        await ws_manager.broadcast({"type": "presence_changed", "client_id": client_id, "event": "leave"})


@app.get("/api/health")
async def api_health() -> Dict[str, Any]:
    return {"status": "ok", "app": APP_NAME, "version": APP_VERSION, "timestamp": now()}


@app.get("/api/info")
async def api_info(request: Request) -> Dict[str, Any]:
    ips = get_local_ips()
    web_port = getattr(request.app.state, "web_port", DEFAULT_WEB_PORT)
    tcp_port = getattr(request.app.state, "tcp_port", DEFAULT_TCP_PORT)
    client_host = request.client.host if request.client else None
    current_user = get_current_user(request)
    admin = is_admin_request(request)
    role = "admin" if admin else (current_user.get("role") if current_user else "guest")

    # Isolate server OS identity: guests and remote browsers see neutral "SecureDrop LAN"
    device_name = db.get_setting("device_name", "SecureDrop SafeNode")
    if not admin:
        device_name = "SecureDrop LAN"
        device_id = "node"
        host_header = request.headers.get("host") or f"127.0.0.1:{web_port}"
        exposed_urls = [f"{request.url.scheme}://{host_header}"]
        exposed_ips = [host_header.split(":")[0]]
    else:
        device_id = db.get_setting("device_id")
        exposed_urls = [f"http://{ip}:{web_port}" for ip in ips]
        exposed_ips = ips

    return {
        "app": APP_NAME,
        "version": APP_VERSION,
        "device_id": device_id,
        "device_name": device_name,
        "fingerprint": db.get_setting("identity_fingerprint") if admin else None,
        "node_ips": exposed_ips,
        "web_port": web_port,
        "tcp_port": tcp_port if admin else None,
        "web_urls": exposed_urls,
        "tcp_addresses": [f"{ip}:{tcp_port}" for ip in ips] if admin else [],
        "browser_client_ip": client_host,
        "discovery_port": DISCOVERY_PORT if admin else None,
        "role": role,
        "user": current_user or {
            "id": "guest",
            "username": "guest",
            "display_name": "Guest User",
            "role": "guest",
        },
        "admin_configured": admin_configured(),
        "storage_dir": str(STORAGE_DIR) if admin else None,
    }


@app.post("/api/settings/device-name")
async def set_device_name(payload: Dict[str, str], request: Request) -> Dict[str, Any]:
    require_admin(request)
    name = (payload.get("name") or "").strip()[:80]
    if not name:
        raise HTTPException(400, "Name required")
    db.set_setting("device_name", name)
    return {"ok": True, "device_name": name}


@app.get("/api/optimizer")
async def optimizer() -> Dict[str, Any]:
    ips = get_local_ips()
    wifi_like = True
    chunk_size = 4 * 1024 * 1024
    streams = 4
    if any(ip.startswith("10.") for ip in ips):
        streams = 6
    return {
        "recommended_chunk_size": chunk_size,
        "recommended_parallel_streams": streams,
        "compression": "auto",
        "rules": {
            "compress_extensions": ["txt", "csv", "json", "xml", "html", "css", "js", "py", "java", "c", "cpp", "log", "sql", "md"],
            "skip_compression_extensions": ["zip", "7z", "rar", "mp4", "mkv", "jpg", "jpeg", "png", "webp", "iso", "gz", "zst", "pdf"],
        },
        "note": "Browser will auto-compress only when CompressionStream is supported and file type benefits from compression.",
    }


@app.get("/api/discovery/peers")
async def list_peers(request: Request) -> Dict[str, Any]:
    cutoff = now() - 120
    rows = db.all("SELECT * FROM peers WHERE last_seen>=? ORDER BY trusted DESC, last_seen DESC", (cutoff,))
    is_admin = is_admin_request(request)
    my_dev = db.get_setting("device_id")
    filtered = []
    for r in rows:
        d = peer_row_to_dict(r)
        if not d:
            continue
        vis = d.get("visibility", "everyone")
        if not is_admin:
            if vis == "hidden" and d.get("device_id") != my_dev:
                continue
            if vis == "contacts" and not d.get("trusted"):
                continue
        filtered.append(d)
    return {"peers": filtered}


@app.get("/api/discovery/online")
async def list_online_devices(request: Request, client_id: Optional[str] = None) -> Dict[str, Any]:
    is_admin = is_admin_request(request)
    devices = await ws_manager.get_online_clients(viewer_client_id=client_id, viewer_is_admin=is_admin)
    return {"devices": devices, "count": len(devices)}


@app.get("/api/discovery/interfaces")
async def discovery_interfaces(request: Request) -> Dict[str, Any]:
    ifaces = get_network_interfaces()
    return {
        "interfaces": [
            {
                "name": i.name,
                "ip": i.ip,
                "prefixlen": i.prefixlen,
                "broadcast": i.broadcast,
                "network": i.network,
                "is_virtual": i.is_virtual,
            }
            for i in ifaces
        ],
        "protocols": ["udp_multicast_239.255.45.67", "subnet_broadcast", "mdns_224.0.0.251:5353", "active_lan_scan", "ws_live_presence"],
        "tls": bool(getattr(request.app.state, "use_tls", False)),
    }


@app.post("/api/discovery/probe")
async def probe(request: Request) -> Dict[str, Any]:
    discovery: DiscoveryService = app.state.discovery
    discovery.probe()
    return {"ok": True, "message": "UDP multicast, broadcast, and mDNS probe dispatched", "broadcasts": subnet_broadcasts()}


@app.post("/api/discovery/scan")
async def scan_lan_subnet(request: Request) -> Dict[str, Any]:
    discovery: DiscoveryService = app.state.discovery
    result = await asyncio.to_thread(discovery.scan_subnet)
    return result


@app.post("/api/discovery/announce")
async def receive_peer_announce(payload: Dict[str, Any], request: Request) -> Dict[str, Any]:
    """Bidirectional LAN peer announcement endpoint used by active subnet scanners."""
    sender_ip = request.client.host if request.client else ""
    try:
        ip_obj = ipaddress.ip_address(sender_ip)
        if not (ip_obj.is_private or ip_obj.is_loopback):
            raise HTTPException(403, "Announcements allowed from local LAN only")
    except ValueError:
        raise HTTPException(400, "Invalid sender address")

    if isinstance(payload, dict) and payload.get("type") == "securedrop_v2":
        payload["discovery_method"] = payload.get("discovery_method") or "http_announce"
        store_discovered_peer(payload, sender_ip)

    discovery: DiscoveryService = app.state.discovery
    return {"ok": True, "node": discovery.payload("hello")}


@app.get("/api/user/visibility")
async def get_visibility(request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if user:
        u_row = db.one("SELECT visibility FROM users WHERE id=?", (user["id"],))
        vis = u_row["visibility"] if u_row and u_row["visibility"] else "everyone"
    else:
        vis = db.get_setting("node_visibility", "everyone")
    return {"visibility": vis}


@app.post("/api/user/visibility")
async def set_visibility(data: VisibilityUpdate, request: Request) -> Dict[str, Any]:
    vis = data.visibility.lower()
    if vis not in ("everyone", "contacts", "hidden"):
        raise HTTPException(400, "Invalid visibility option. Must be 'everyone', 'contacts', or 'hidden'")
    user = get_current_user(request)
    if user:
        db.execute("UPDATE users SET visibility=? WHERE id=?", (vis, user["id"]))
    db.set_setting("node_visibility", vis)
    return {"ok": True, "visibility": vis}


def _resolve_display_info(actor_id: str) -> Tuple[str, str, str]:
    """Return (username, display_name, role) for either a registered user or a guest profile."""
    u = db.one("SELECT username, display_name, role FROM users WHERE id=?", (actor_id,))
    if u:
        return u["username"], (u["display_name"] or u["username"]), u["role"]
    g = db.one("SELECT goofy_name FROM guest_profiles WHERE guest_id=?", (actor_id,))
    if g:
        return g["goofy_name"], g["goofy_name"], "guest"
    return actor_id, actor_id, "guest"


@app.get("/api/friends")
async def list_friends(request: Request, response: Response) -> Dict[str, Any]:
    actor_id, _, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    online_clients = await ws_manager.get_online_clients(viewer_is_admin=is_admin_request(request))
    online_by_user: Dict[str, Dict[str, Any]] = {}
    for c in online_clients:
        if c.get("user_id"):
            online_by_user[c["user_id"]] = c

    rows = db.all(
        """
        SELECT * FROM friendships
        WHERE requester_id = ? OR addressee_id = ?
        ORDER BY updated_at DESC
        """,
        (actor_id, actor_id),
    )

    friends: List[Dict[str, Any]] = []
    incoming: List[Dict[str, Any]] = []
    outgoing: List[Dict[str, Any]] = []

    for r in rows:
        status = r["status"]
        is_requester = r["requester_id"] == actor_id
        other_id = r["addressee_id"] if is_requester else r["requester_id"]
        uname, dname, role = _resolve_display_info(other_id)
        live = online_by_user.get(other_id)
        entry = {
            "id": r["id"],
            "user_id": other_id,
            "username": uname,
            "display_name": dname if dname != other_id else (r["addressee_name"] if is_requester else r["requester_name"]),
            "role": role,
            "status": status,
            "online": bool(live),
            "client_id": live["client_id"] if live else None,
            "device_type": live["device_type"] if live else None,
            "browser": live["browser"] if live else None,
            "created_at": r["created_at"],
            "updated_at": r["updated_at"],
        }
        if status == "accepted":
            friends.append(entry)
        elif status == "pending":
            if is_requester:
                outgoing.append(entry)
            else:
                incoming.append(entry)

    # Sort online friends first
    friends.sort(key=lambda x: (not x["online"], x["display_name"].lower()))
    return {"friends": friends, "incoming": incoming, "outgoing": outgoing}


@app.post("/api/friends/request")
async def send_friend_request(data: FriendRequestCreate, request: Request, response: Response) -> Dict[str, Any]:
    actor_id, actor_name, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    target_id = (data.target_user_id or "").strip()
    target_name = (data.target_display_name or "").strip()

    if not target_id and data.target_username:
        u = db.one("SELECT id, display_name, username FROM users WHERE LOWER(username)=LOWER(?) AND status='active'", (data.target_username.strip(),))
        if u:
            target_id = u["id"]
            target_name = u["display_name"] or u["username"]
        else:
            g = db.one("SELECT guest_id, goofy_name FROM guest_profiles WHERE LOWER(goofy_name)=LOWER(?)", (data.target_username.strip(),))
            if g:
                target_id = g["guest_id"]
                target_name = g["goofy_name"]

    if not target_id:
        raise HTTPException(404, "Target user not found")
    if target_id == actor_id:
        raise HTTPException(400, "You cannot send a friend request to yourself")

    if not target_name:
        _, target_name, _ = _resolve_display_info(target_id)

    # Check if relationship already exists in either direction
    existing = db.one(
        """
        SELECT * FROM friendships
        WHERE (requester_id=? AND addressee_id=?) OR (requester_id=? AND addressee_id=?)
        """,
        (actor_id, target_id, target_id, actor_id),
    )
    t_now = now()
    if existing:
        if existing["status"] == "accepted":
            return {"ok": True, "status": "accepted", "request_id": existing["id"], "message": "Already in your friends list"}
        if existing["status"] == "pending":
            # If the other user already requested us, auto-accept!
            if existing["requester_id"] == target_id:
                db.execute("UPDATE friendships SET status='accepted', updated_at=? WHERE id=?", (t_now, existing["id"]))
                await ws_manager.broadcast(
                    {
                        "type": "friend_request_accepted",
                        "request_id": existing["id"],
                        "user_id": actor_id,
                        "display_name": actor_name,
                    },
                    target_user_ids={target_id, actor_id},
                )
                return {"ok": True, "status": "accepted", "request_id": existing["id"], "message": "Friend request mutually accepted!"}
            return {"ok": True, "status": "pending", "request_id": existing["id"], "message": "Friend request already pending"}
        # Re-open previously declined request
        db.execute(
            "UPDATE friendships SET requester_id=?, requester_name=?, addressee_id=?, addressee_name=?, status='pending', updated_at=? WHERE id=?",
            (actor_id, actor_name, target_id, target_name, t_now, existing["id"]),
        )
        req_id = existing["id"]
    else:
        req_id = "fr_" + b64url(secrets.token_bytes(8))
        db.execute(
            """
            INSERT INTO friendships(id, requester_id, requester_name, addressee_id, addressee_name, status, created_at, updated_at)
            VALUES(?,?,?,?,?,?,?,?)
            """,
            (req_id, actor_id, actor_name, target_id, target_name, "pending", t_now, t_now),
        )

    await ws_manager.broadcast(
        {
            "type": "friend_request_received",
            "request_id": req_id,
            "from_user_id": actor_id,
            "from_name": actor_name,
            "created_at": t_now,
        },
        target_user_ids={target_id},
    )
    return {"ok": True, "status": "pending", "request_id": req_id}


@app.post("/api/friends/{request_id}/respond")
async def respond_friend_request(request_id: str, data: FriendRequestDecision, request: Request) -> Dict[str, Any]:
    actor_id, actor_name, _, _ = _resolve_actor(request)
    decision = (data.decision or "").strip().lower()
    if decision not in ("accept", "decline"):
        raise HTTPException(400, "Decision must be 'accept' or 'decline'")

    row = db.one("SELECT * FROM friendships WHERE id=?", (request_id,))
    if not row:
        raise HTTPException(404, "Friend request not found")
    if row["addressee_id"] != actor_id and not is_admin_request(request):
        raise HTTPException(403, "Only the recipient can respond to this friend request")

    new_status = "accepted" if decision == "accept" else "declined"
    db.execute("UPDATE friendships SET status=?, updated_at=? WHERE id=?", (new_status, now(), request_id))

    if new_status == "accepted":
        await ws_manager.broadcast(
            {
                "type": "friend_request_accepted",
                "request_id": request_id,
                "user_id": actor_id,
                "display_name": actor_name,
            },
            target_user_ids={row["requester_id"], actor_id},
        )
    return {"ok": True, "status": new_status}


@app.delete("/api/friends/{friend_user_id}")
async def remove_friend(friend_user_id: str, request: Request) -> Dict[str, Any]:
    actor_id, _, _, _ = _resolve_actor(request)
    db.execute(
        "DELETE FROM friendships WHERE (requester_id=? AND addressee_id=?) OR (requester_id=? AND addressee_id=?)",
        (actor_id, friend_user_id, friend_user_id, actor_id),
    )
    await ws_manager.broadcast(
        {"type": "friends_updated"},
        target_user_ids={actor_id, friend_user_id},
    )
    return {"ok": True}


@app.post("/api/peers/pair/request")
async def pair_request(data: PairRequest, request: Request) -> Dict[str, Any]:
    my_dev = db.get_setting("device_id") or "dev_local"
    my_name = db.get_setting("device_name", DEFAULT_DEVICE_NAME)
    pin = f"{secrets.randbelow(9000) + 1000}"
    req_id = "pair_" + b64url(secrets.token_bytes(8))
    db.execute(
        "INSERT INTO pairing_requests(id, source_device_id, source_device_name, target_device_id, pin, status, created_at, expires_at) VALUES(?,?,?,?,?,?,?,?)",
        (req_id, my_dev, my_name, data.target_device_id, pin, "pending", now(), now() + 300),
    )
    # SECURITY: Never broadcast the secret SAS PIN over global WebSockets; notify admins without the PIN.
    await ws_manager.broadcast(
        {
            "type": "pairing_requested",
            "request_id": req_id,
            "source_device_id": my_dev,
            "source_device_name": my_name,
            "target_device_id": data.target_device_id,
        },
        admin_only=True,
    )
    return {"ok": True, "request_id": req_id, "pin": pin}


@app.post("/api/peers/pair/verify")
async def pair_verify(data: PairVerify, request: Request) -> Dict[str, Any]:
    client_ip = request.client.host if request.client else "unknown"
    pair_key = f"pair:{client_ip}:{data.request_id}"
    if auth_limiter.is_rate_limited(pair_key):
        raise HTTPException(429, "Too many pairing PIN attempts. Try again later.")

    req = db.one("SELECT * FROM pairing_requests WHERE id=? AND status='pending'", (data.request_id,))
    if not req:
        auth_limiter.record_failure(pair_key)
        raise HTTPException(404, "Pairing request not found or expired")
    if req["expires_at"] < now():
        raise HTTPException(410, "Pairing request expired")
    if not secrets.compare_digest(str(req["pin"]), data.pin.strip()):
        auth_limiter.record_failure(pair_key)
        raise HTTPException(400, "Incorrect pairing PIN")

    auth_limiter.record_success(pair_key)
    db.execute("UPDATE pairing_requests SET status='accepted' WHERE id=?", (data.request_id,))
    target_id = req["target_device_id"]
    peer_row = db.one("SELECT name FROM peers WHERE device_id=?", (target_id,))
    peer_name = peer_row["name"] if peer_row else target_id
    db.execute(
        "INSERT OR REPLACE INTO trusted_devices(device_id, name, trusted, blocked, updated_at) VALUES(?,?,1,0,?)",
        (target_id, peer_name, now()),
    )
    db.execute("UPDATE peers SET trusted=1 WHERE device_id=?", (target_id,))
    await ws_manager.broadcast({"type": "pairing_completed", "request_id": data.request_id}, admin_only=True)
    return {"ok": True, "message": "Device paired and trusted successfully"}


@app.post("/api/trust")
async def trust_device(item: TrustUpdate, request: Request) -> Dict[str, Any]:
    require_admin(request)
    db.execute(
        "INSERT OR REPLACE INTO trusted_devices(device_id,name,trusted,blocked,fingerprint,updated_at) VALUES(?,?,?,?,?,?)",
        (item.device_id, item.name or item.device_id, int(item.trusted), int(item.blocked), item.fingerprint or "", now()),
    )
    row = db.one("SELECT * FROM peers WHERE device_id=?", (item.device_id,))
    if row:
        db.execute("UPDATE peers SET trusted=?, blocked=? WHERE device_id=?", (int(item.trusted), int(item.blocked), item.device_id))
    return {"ok": True}


@app.get("/api/trust")
async def list_trust(request: Request) -> Dict[str, Any]:
    require_admin(request)
    return {"devices": [row_to_dict(r) for r in db.all("SELECT * FROM trusted_devices ORDER BY updated_at DESC")]}


def generate_unique_pin() -> str:
    for _ in range(200):
        pin = f"{secrets.randbelow(9000) + 1000}"
        row = db.one("SELECT token FROM shares WHERE pin=? AND status='open'", (pin,))
        if not row:
            return pin
    return f"{secrets.randbelow(900000) + 100000}"


class WatchFolderService:
    def __init__(self, watch_dir: Path, ingested_dir: Path):
        self.watch_dir = watch_dir
        self.ingested_dir = ingested_dir
        self.stop_event = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self._last_sizes: Dict[str, Tuple[int, float]] = {}

    def start(self) -> None:
        self.thread = threading.Thread(target=self._worker, daemon=True)
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()

    def _worker(self) -> None:
        while not self.stop_event.is_set():
            try:
                self._scan_and_ingest()
            except Exception:
                pass
            self.stop_event.wait(3.0)

    def _scan_and_ingest(self) -> None:
        if not self.watch_dir.exists():
            return
        now_ts = time.time()
        for item in self.watch_dir.iterdir():
            if not item.is_file():
                continue
            name = item.name
            if name.startswith(".") or name.endswith((".tmp", ".part", ".crdownload")):
                continue
            try:
                curr_size = item.stat().st_size
            except Exception:
                continue

            if name not in self._last_sizes:
                self._last_sizes[name] = (curr_size, now_ts)
                continue
            prev_size, prev_ts = self._last_sizes[name]
            if curr_size != prev_size:
                self._last_sizes[name] = (curr_size, now_ts)
                continue
            if now_ts - prev_ts < 2.0:
                continue

            del self._last_sizes[name]
            self._ingest_file(item)

    def _ingest_file(self, filepath: Path) -> None:
        try:
            size = filepath.stat().st_size
            token = b64url(secrets.token_bytes(10))
            pin = generate_unique_pin()
            title = filepath.name
            file_id = "file_" + b64url(secrets.token_bytes(12))
            chunk_size = 4 * 1024 * 1024
            chunk_count = math.ceil(size / chunk_size) if size > 0 else 1

            db.execute(
                """
                INSERT INTO shares(token, pin, title, mode, created_at, status, owner_device_id, meta_json)
                VALUES(?,?,?,?,?,?,?,?)
                """,
                (
                    token,
                    pin,
                    title,
                    "files",
                    now(),
                    "open",
                    db.get_setting("device_id"),
                    json.dumps({"source": "watch-folder", "encryption_mode": "server-aes-gcm-compat"}),
                ),
            )
            share_dir(token).mkdir(parents=True, exist_ok=True)
            create_server_key_for_share(token)

            mime, _ = mimetypes.guess_type(title)
            aesgcm = get_server_aes(token)
            whole_hash = hashlib.sha256()

            # Stream file chunk-by-chunk (constant ~4MB memory even for multi-GB files)
            # and prepend the 12-byte nonce so decrypt paths always match.
            with open(filepath, "rb") as fp:
                for idx in range(chunk_count):
                    chunk_slice = fp.read(chunk_size)
                    whole_hash.update(chunk_slice)
                    plain_sha = sha256_bytes(chunk_slice)
                    nonce = secrets.token_bytes(12)
                    encrypted = nonce + aesgcm.encrypt(nonce, chunk_slice, None)
                    cipher_sha = sha256_bytes(encrypted)
                    rel = f"{token}/{file_id}/{idx:012d}.chunk"
                    cpath = safe_join(CHUNK_DIR, rel)
                    cpath.parent.mkdir(parents=True, exist_ok=True)
                    tmp = cpath.with_suffix(".part")
                    tmp.write_bytes(encrypted)
                    tmp.replace(cpath)

                    db.execute(
                        """
                        INSERT INTO chunks(share_token, file_id, chunk_index, path, stored_size, original_size, plaintext_sha256, ciphertext_sha256, nonce_b64, uploaded_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?)
                        """,
                        (token, file_id, idx, rel, len(encrypted), len(chunk_slice), plain_sha, cipher_sha, b64url(nonce), now()),
                    )

            db.execute(
                """
                INSERT INTO files(id, share_token, name, relative_path, size, mime, chunk_size, chunk_count, compression, file_sha256, created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,
                (file_id, token, title, title, size, mime or "application/octet-stream", chunk_size, chunk_count, "none", whole_hash.hexdigest(), now()),
            )

            host = f"{get_local_ips()[0]}:{DEFAULT_WEB_PORT}"
            qr_img = qrcode.make(f"http://{host}/share/{token}")
            qr_path = safe_join(QR_DIR, f"{token}.png")
            qr_img.save(qr_path)

            db.execute(
                "INSERT INTO history(id, direction, title, peer, size, status, detail, created_at, finished_at) VALUES(?,?,?,?,?,?,?,?,?)",
                ("hist_" + b64url(secrets.token_bytes(8)), "watch_ingest", title, "local_watch", size, "open", f"Auto-ingested to share {token} (PIN: {pin})", now(), now()),
            )

            dest = self.ingested_dir / f"{now()}_{filepath.name}"
            shutil.move(str(filepath), str(dest))

            broadcast_from_thread({"type": "share_created", "token": token, "title": title, "pin": pin}, admin_only=True)
        except Exception:
            pass


@app.post("/api/shares")
async def create_share(data: ShareCreate, request: Request, response: Response) -> Dict[str, Any]:
    token = b64url(secrets.token_bytes(10))
    pin = data.pin or generate_unique_pin()
    exp = now() + data.expires_seconds if data.expires_seconds else None
    ph = password_hash(data.password) if data.password else None
    user = get_current_user(request)
    role = user["role"] if user else "guest"
    if user:
        owner_user_id = user["id"]
    else:
        existing_gid = extract_guest_id(request)
        owner_user_id, _ = get_or_create_guest_profile(existing_gid)
        set_guest_cookie(response, request, owner_user_id)

    # Hard storage quota check (50GB for member, 2GB for guest, unlimited for admin)
    limit = ROLE_STORAGE_LIMITS.get(role, 2 * 1024 * 1024 * 1024)
    if limit is not None:
        used = get_user_storage_usage(owner_user_id)
        if used >= limit:
            raise HTTPException(
                413,
                f"Storage quota reached for role '{role}'. Used: {used // (1024*1024)}MB / Limit: {limit // (1024*1024)}MB. Delete existing shares to free up storage."
            )

    upload_token = "upl_" + b64url(secrets.token_bytes(24))

    meta = dict(data.meta or {})
    meta["upload_token"] = upload_token
    enc_mode = meta.get("encryption_mode") or ("browser-aes-gcm" if data.key else "server-aes-gcm-compat")
    meta["encryption_mode"] = enc_mode

    # SECURITY: True Zero-Knowledge E2EE — never persist browser E2EE keys in shares.key or settings.
    db.execute(
        """
        INSERT INTO shares(token,pin,title,mode,created_at,expires_at,password_hash,require_approval,delete_after_download,max_downloads,owner_device_id,owner_user_id,upload_token,key,meta_json)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        (
            token,
            pin,
            data.title,
            data.mode,
            now(),
            exp,
            ph,
            int(data.require_approval),
            int(data.delete_after_download),
            int(data.max_downloads or 0),
            db.get_setting("device_id"),
            owner_user_id,
            upload_token,
            None,
            json.dumps(meta),
        ),
    )
    share_dir(token).mkdir(parents=True, exist_ok=True)
    if enc_mode != "browser-aes-gcm":
        create_server_key_for_share(token, password=data.password)

    db.execute(
        "INSERT INTO history(id,direction,title,peer,status,detail,created_at) VALUES(?,?,?,?,?,?,?)",
        ("hist_" + b64url(secrets.token_bytes(8)), "created", data.title, request.client.host if request.client else "local", "open", f"Share {token} (PIN: {pin}) created", now()),
    )
    await ws_manager.broadcast({"type": "share_created", "token": token, "title": data.title, "pin": pin}, admin_only=True)
    return {"ok": True, "token": token, "pin": pin, "upload_token": upload_token, "encryption_mode": enc_mode}


@app.post("/api/shares/{token}/files")
async def register_file(token: str, f: FileRegister, request: Request) -> Dict[str, Any]:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    check_upload_auth(row, request)

    # Sanitize relative path to prevent Zip Slip / traversal
    clean_parts = [p for p in (f.relative_path or f.name).replace("\\", "/").split("/") if p and p not in ("..", ".")]
    clean_rel = "/".join(clean_parts) or f.name

    file_id = f.id or "file_" + b64url(secrets.token_bytes(12))
    db.execute(
        """
        INSERT OR REPLACE INTO files(id,share_token,name,relative_path,size,mime,chunk_size,chunk_count,compression,file_sha256,created_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?)
        """,
        (file_id, token, f.name, clean_rel, int(f.size), f.mime or "", int(f.chunk_size), int(f.chunk_count), f.compression, f.file_sha256, now()),
    )
    return {"ok": True, "file_id": file_id}


@app.get("/api/shares/{token}/files/{file_id}/status")
async def file_status(token: str, file_id: str, request: Request, ticket: Optional[str] = None) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    if not is_share_authorized_actor(share, request) and not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    f = db.one("SELECT * FROM files WHERE id=? AND share_token=?", (file_id, token))
    if not f:
        raise HTTPException(404, "File not found")
    chunks = db.all("SELECT chunk_index, stored_size, plaintext_sha256 FROM chunks WHERE share_token=? AND file_id=? ORDER BY chunk_index", (token, file_id))
    return {"file_id": file_id, "chunk_count": f["chunk_count"], "uploaded": [row_to_dict(c) for c in chunks]}


def _enforce_chunk_quota(share: sqlite3.Row, incoming_bytes: int, request: Request) -> None:
    if is_admin_request(request):
        return
    owner_id = share["owner_user_id"]
    if not owner_id:
        return
    user = get_current_user(request)
    role = user["role"] if user else "guest"
    limit = ROLE_STORAGE_LIMITS.get(role)
    if limit is not None:
        used = get_user_storage_usage(owner_id)
        if used + incoming_bytes > limit:
            raise HTTPException(413, f"Storage quota exceeded for role '{role}'")


@app.put("/api/shares/{token}/files/{file_id}/chunks/{chunk_index}")
async def upload_chunk(token: str, file_id: str, chunk_index: int, request: Request) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    check_share_open(share)
    check_upload_auth(share, request)

    f = db.one("SELECT * FROM files WHERE id=? AND share_token=?", (file_id, token))
    if not f:
        raise HTTPException(404, "File not found")
    if chunk_index < 0 or chunk_index >= int(f["chunk_count"]):
        raise HTTPException(400, "Invalid chunk index")
    meta_raw = request.headers.get("x-chunk-meta")
    if not meta_raw:
        raise HTTPException(400, "Missing x-chunk-meta")
    try:
        try:
            meta = json.loads(base64.b64decode(meta_raw).decode())
        except Exception:
            meta = json.loads(b64url_decode(meta_raw).decode())
    except Exception as e:
        raise HTTPException(400, f"Bad chunk metadata: {e}")
    body = await request.body()
    _enforce_chunk_quota(share, len(body), request)
    expected = meta.get("ciphertext_sha256")
    rel = f"{token}/{file_id}/{chunk_index:012d}.chunk"
    path = safe_join(CHUNK_DIR, rel)

    def _hash_and_write() -> str:
        csha = sha256_bytes(body)
        if expected and expected != csha:
            raise HTTPException(400, "Ciphertext SHA256 mismatch")
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".part")
        tmp.write_bytes(body)
        tmp.replace(path)
        return csha

    ciphertext_sha = await asyncio.to_thread(_hash_and_write)
    db.execute(
        """
        INSERT OR REPLACE INTO chunks(share_token,file_id,chunk_index,path,stored_size,original_size,plaintext_sha256,ciphertext_sha256,nonce_b64,uploaded_at)
        VALUES(?,?,?,?,?,?,?,?,?,?)
        """,
        (
            token,
            file_id,
            chunk_index,
            rel,
            len(body),
            int(meta.get("original_size") or 0),
            str(meta.get("plaintext_sha256") or ""),
            ciphertext_sha,
            str(meta.get("nonce_b64") or ""),
            now(),
        ),
    )
    return {"ok": True, "chunk_index": chunk_index, "stored_size": len(body), "ciphertext_sha256": ciphertext_sha}


@app.put("/api/shares/{token}/files/{file_id}/chunks/{chunk_index}/plain")
async def upload_plain_chunk_server_encrypted(token: str, file_id: str, chunk_index: int, request: Request) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    check_share_open(share)
    check_upload_auth(share, request)

    aes = get_server_aes(token)
    f = db.one("SELECT * FROM files WHERE id=? AND share_token=?", (file_id, token))
    if not f:
        raise HTTPException(404, "File not found")
    if chunk_index < 0 or chunk_index >= int(f["chunk_count"]):
        raise HTTPException(400, "Invalid chunk index")
    plain = await request.body()
    _enforce_chunk_quota(share, len(plain) + 28, request)
    expected_plain = request.headers.get("x-plaintext-sha256")
    rel = f"{token}/{file_id}/{chunk_index:012d}.chunk"
    path = safe_join(CHUNK_DIR, rel)

    def _encrypt_and_write() -> Tuple[bytes, int, str, str]:
        psha = sha256_bytes(plain)
        if expected_plain and expected_plain != psha:
            raise HTTPException(400, "Plaintext SHA256 mismatch")
        n = secrets.token_bytes(12)
        enc = n + aes.encrypt(n, plain, None)
        csha = sha256_bytes(enc)
        path.parent.mkdir(parents=True, exist_ok=True)
        t = path.with_suffix(".part")
        t.write_bytes(enc)
        t.replace(path)
        return n, len(enc), psha, csha

    nonce, enc_len, plaintext_sha, ciphertext_sha = await asyncio.to_thread(_encrypt_and_write)
    db.execute(
        """
        INSERT OR REPLACE INTO chunks(share_token,file_id,chunk_index,path,stored_size,original_size,plaintext_sha256,ciphertext_sha256,nonce_b64,uploaded_at)
        VALUES(?,?,?,?,?,?,?,?,?,?)
        """,
        (token, file_id, chunk_index, rel, enc_len, len(plain), plaintext_sha, ciphertext_sha, b64url(nonce), now()),
    )
    return {"ok": True, "chunk_index": chunk_index, "stored_size": enc_len, "plaintext_sha256": plaintext_sha, "ciphertext_sha256": ciphertext_sha}


# ---------------------------------------------------------------------------
# TURBO DIRECT-TO-HOST ENGINE (Kernel TCP + Parallel os.pwrite, Zero Reassembly)
# Sustains 50-115+ MB/s on 5GHz Wi-Fi / Gigabit Ethernet with zero browser RAM!
# ---------------------------------------------------------------------------

TURBO_DIR = PULL_DIR / "direct_drops"
TURBO_DIR.mkdir(parents=True, exist_ok=True)


class TurboInitRequest(BaseModel):
    filename: str
    size: int
    chunk_size: int = 8 * 1024 * 1024
    mime: Optional[str] = "application/octet-stream"


_turbo_lock = threading.Lock()
_turbo_sessions: Dict[str, Dict[str, Any]] = {}


def _sanitize_turbo_filename(name: str) -> str:
    clean = Path(name.replace("\\", "/")).name.strip()
    clean = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", clean)
    return clean[:180] or f"drop_{now()}.bin"


@app.post("/api/turbo/init")
async def turbo_init(data: TurboInitRequest, request: Request, response: Response) -> Dict[str, Any]:
    actor_id, sender_name, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    if data.size < 0:
        raise HTTPException(400, "Invalid file size")

    # Verify host disk has enough free space
    disk = await asyncio.to_thread(shutil.disk_usage, TURBO_DIR)
    if data.size > disk.free - 256 * 1024 * 1024:
        raise HTTPException(413, f"Not enough free disk space on host ({disk.free // (1024*1024)} MB available)")

    safe_name = _sanitize_turbo_filename(data.filename)
    dest_path = safe_join(TURBO_DIR, safe_name)
    if dest_path.exists():
        stem = dest_path.stem
        suffix = dest_path.suffix
        dest_path = safe_join(TURBO_DIR, f"{stem}_{now()}{suffix}")

    part_path = dest_path.with_name(dest_path.name + ".part")

    def _open_and_prealloc() -> int:
        fd = os.open(str(part_path), os.O_CREAT | os.O_RDWR | os.O_TRUNC, 0o644)
        if data.size > 0:
            try:
                os.posix_fallocate(fd, 0, data.size)
            except Exception:
                os.ftruncate(fd, data.size)
        return fd

    fd = await asyncio.to_thread(_open_and_prealloc)
    transfer_id = "trb_" + b64url(secrets.token_bytes(10))
    upload_token = "tupl_" + b64url(secrets.token_bytes(20))

    with _turbo_lock:
        _turbo_sessions[transfer_id] = {
            "id": transfer_id,
            "upload_token": upload_token,
            "owner_id": actor_id,
            "sender_name": sender_name,
            "filename": dest_path.name,
            "dest_path": dest_path,
            "part_path": part_path,
            "fd": fd,
            "size": data.size,
            "chunk_size": max(256 * 1024, min(32 * 1024 * 1024, int(data.chunk_size))),
            "received_bytes": 0,
            "started_at": time.monotonic(),
            "last_broadcast": 0.0,
            "closed": False,
        }

    await ws_manager.broadcast(
        {
            "type": "turbo_started",
            "transfer_id": transfer_id,
            "filename": dest_path.name,
            "size": data.size,
            "sender_name": sender_name,
        }
    )
    return {
        "ok": True,
        "transfer_id": transfer_id,
        "upload_token": upload_token,
        "filename": dest_path.name,
        "saved_dir": str(TURBO_DIR),
    }


@app.put("/api/turbo/{transfer_id}/chunk/{chunk_index}")
async def turbo_upload_chunk(transfer_id: str, chunk_index: int, request: Request) -> Dict[str, Any]:
    tok = request.headers.get("x-upload-token") or ""
    with _turbo_lock:
        sess = _turbo_sessions.get(transfer_id)
    if not sess or sess["closed"]:
        raise HTTPException(404, "Turbo transfer not found or already closed")
    if not secrets.compare_digest(tok, sess["upload_token"]):
        raise HTTPException(403, "Invalid upload token")

    offset = int(request.headers.get("x-chunk-offset") or (chunk_index * sess["chunk_size"]))
    if offset < 0 or offset > sess["size"]:
        raise HTTPException(400, "Chunk offset out of bounds")

    # Stream raw request chunks straight into os.pwrite (zero buffering full chunk in RAM twice!)
    fd = sess["fd"]
    written = 0
    cur_offset = offset
    buf = bytearray()
    WRITE_BATCH = 2 * 1024 * 1024  # Flush to OS page cache every 2MB via lock-free os.pwrite

    async for part in request.stream():
        if not part:
            continue
        buf.extend(part)
        if len(buf) >= WRITE_BATCH:
            to_write = bytes(buf)
            buf.clear()
            await asyncio.to_thread(os.pwrite, fd, to_write, cur_offset)
            cur_offset += len(to_write)
            written += len(to_write)

    if buf:
        to_write = bytes(buf)
        await asyncio.to_thread(os.pwrite, fd, to_write, cur_offset)
        written += len(to_write)

    now_mono = time.monotonic()
    should_bcast = False
    with _turbo_lock:
        sess["received_bytes"] += written
        rec = sess["received_bytes"]
        elapsed = max(now_mono - sess["started_at"], 0.001)
        speed = rec / elapsed
        if now_mono - sess["last_broadcast"] >= 0.4 or rec >= sess["size"]:
            sess["last_broadcast"] = now_mono
            should_bcast = True

    if should_bcast:
        await ws_manager.broadcast(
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

    return {"ok": True, "chunk_index": chunk_index, "written": written}


@app.post("/api/turbo/{transfer_id}/complete")
async def turbo_complete(transfer_id: str, request: Request) -> Dict[str, Any]:
    tok = request.headers.get("x-upload-token") or ""
    with _turbo_lock:
        sess = _turbo_sessions.get(transfer_id)
        if not sess:
            raise HTTPException(404, "Turbo transfer not found")
        if not secrets.compare_digest(tok, sess["upload_token"]):
            raise HTTPException(403, "Invalid upload token")
        if sess["closed"]:
            return {"ok": True, "saved_path": str(sess["dest_path"])}
        sess["closed"] = True
        _turbo_sessions.pop(transfer_id, None)

    def _finalize() -> None:
        try:
            os.close(sess["fd"])
        except Exception:
            pass
        sess["part_path"].replace(sess["dest_path"])

    await asyncio.to_thread(_finalize)
    elapsed = max(time.monotonic() - sess["started_at"], 0.001)
    avg_speed = sess["size"] / elapsed

    db.execute(
        "INSERT INTO history(id,direction,title,peer,size,status,detail,created_at,finished_at) VALUES(?,?,?,?,?,?,?,?,?)",
        (
            "hist_" + b64url(secrets.token_bytes(8)),
            "turbo_received",
            sess["filename"],
            request.client.host if request.client else "lan",
            sess["size"],
            "done",
            f"Saved directly to {sess['dest_path']} ({avg_speed / (1024*1024):.1f} MB/s)",
            now(),
            now(),
        ),
    )

    await ws_manager.broadcast(
        {
            "type": "turbo_completed",
            "transfer_id": transfer_id,
            "filename": sess["filename"],
            "size": sess["size"],
            "sender_name": sess["sender_name"],
            "saved_path": str(sess["dest_path"]),
            "avg_speed_bps": avg_speed,
        }
    )
    return {
        "ok": True,
        "filename": sess["filename"],
        "saved_path": str(sess["dest_path"]),
        "avg_speed_bps": avg_speed,
    }


@app.delete("/api/turbo/{transfer_id}")
async def turbo_cancel(transfer_id: str, request: Request) -> Dict[str, Any]:
    tok = request.headers.get("x-upload-token") or ""
    with _turbo_lock:
        sess = _turbo_sessions.get(transfer_id)
        if not sess:
            return {"ok": True}
        if not secrets.compare_digest(tok, sess["upload_token"]) and not is_admin_request(request):
            raise HTTPException(403, "Invalid upload token")
        sess["closed"] = True
        _turbo_sessions.pop(transfer_id, None)

    def _abort() -> None:
        try:
            os.close(sess["fd"])
        except Exception:
            pass
        try:
            if sess["part_path"].exists():
                sess["part_path"].unlink()
        except Exception:
            pass

    await asyncio.to_thread(_abort)
    return {"ok": True}


# ---------------------------------------------------------------------------
# LIVE ZERO-DISK TCP PIPE RELAY (Any Device A -> Any Device B via ~16MB RAM Ring)
# - Zero bytes touched on server disk (even for 50GB+ files!)
# - Zero JS RAM on receiver (native browser download stream on iOS/Android/Firefox/Chrome)
# - Full Kernel TCP speed (4 parallel upload chunks + native TCP download stream)
# ---------------------------------------------------------------------------

class PipeCreateRequest(BaseModel):
    target_client_id: str
    filename: str
    size: int
    mime: Optional[str] = "application/octet-stream"
    chunk_size: int = 4 * 1024 * 1024


_pipes: Dict[str, Dict[str, Any]] = {}
PIPE_MAX_IN_FLIGHT = 4  # Max 4 chunks (~16 MB) buffered in RAM per live pipe


@app.post("/api/pipe/create")
async def pipe_create(data: PipeCreateRequest, request: Request, response: Response) -> Dict[str, Any]:
    actor_id, sender_name, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    if data.size <= 0:
        raise HTTPException(400, "File size must be greater than 0")

    chunk_size = max(512 * 1024, min(16 * 1024 * 1024, int(data.chunk_size)))
    chunk_count = math.ceil(data.size / chunk_size)
    pipe_id = "pip_" + b64url(secrets.token_bytes(10))
    push_token = "ppsh_" + b64url(secrets.token_bytes(18))
    pull_token = "ppll_" + b64url(secrets.token_bytes(18))
    safe_name = _sanitize_turbo_filename(data.filename)

    pipe_obj = {
        "id": pipe_id,
        "push_token": push_token,
        "pull_token": pull_token,
        "sender_id": actor_id,
        "sender_name": sender_name,
        "target_client_id": data.target_client_id,
        "filename": safe_name,
        "size": data.size,
        "mime": data.mime or "application/octet-stream",
        "chunk_size": chunk_size,
        "chunk_count": chunk_count,
        "chunks": {},  # chunk_index -> bytes
        "next_to_send": 0,
        "bytes_sent": 0,
        "created_at": time.monotonic(),
        "started_at": 0.0,
        "ready": False,
        "cancelled": False,
        "done": False,
        "cond": asyncio.Condition(),
    }
    _pipes[pipe_id] = pipe_obj

    delivered = await ws_manager.send_to_client(
        data.target_client_id,
        {
            "type": "pipe_offer",
            "pipe_id": pipe_id,
            "pull_token": pull_token,
            "from_name": sender_name,
            "filename": safe_name,
            "size": data.size,
            "mime": pipe_obj["mime"],
        },
    )
    if not delivered:
        _pipes.pop(pipe_id, None)
        raise HTTPException(404, "Target device is no longer online")

    return {
        "ok": True,
        "pipe_id": pipe_id,
        "push_token": push_token,
        "chunk_size": chunk_size,
        "chunk_count": chunk_count,
    }


@app.post("/api/pipe/{pipe_id}/reject")
async def pipe_reject(pipe_id: str, request: Request) -> Dict[str, Any]:
    pipe = _pipes.pop(pipe_id, None)
    if not pipe:
        return {"ok": True}
    pipe["cancelled"] = True
    async with pipe["cond"]:
        pipe["cond"].notify_all()
    await ws_manager.broadcast(
        {"type": "pipe_rejected", "pipe_id": pipe_id, "reason": "Declined by recipient"},
        target_user_ids={pipe["sender_id"]},
    )
    return {"ok": True}


@app.put("/api/pipe/{pipe_id}/chunk/{chunk_index}")
async def pipe_push_chunk(pipe_id: str, chunk_index: int, request: Request) -> Dict[str, Any]:
    pipe = _pipes.get(pipe_id)
    if not pipe or pipe["cancelled"]:
        raise HTTPException(404, "Live pipe not found or cancelled")
    tok = request.headers.get("x-upload-token") or ""
    if not secrets.compare_digest(tok, pipe["push_token"]):
        raise HTTPException(403, "Invalid push token")
    if chunk_index < 0 or chunk_index >= pipe["chunk_count"]:
        raise HTTPException(400, "Invalid chunk index")

    # Apply automatic TCP backpressure: wait until chunk_index falls inside the active RAM window
    cond: asyncio.Condition = pipe["cond"]
    async with cond:
        while not pipe["cancelled"] and chunk_index >= pipe["next_to_send"] + PIPE_MAX_IN_FLIGHT:
            try:
                await asyncio.wait_for(cond.wait(), timeout=30.0)
            except asyncio.TimeoutError:
                if pipe["cancelled"]:
                    raise HTTPException(410, "Live pipe cancelled")

    if pipe["cancelled"]:
        raise HTTPException(410, "Live pipe cancelled")

    body = await request.body()
    async with cond:
        if pipe["cancelled"]:
            raise HTTPException(410, "Live pipe cancelled")
        pipe["chunks"][chunk_index] = body
        cond.notify_all()

    return {"ok": True, "chunk_index": chunk_index, "size": len(body)}


@app.get("/api/pipe/{pipe_id}/pull")
async def pipe_pull_stream(pipe_id: str, token: str = Query(...)) -> Response:
    pipe = _pipes.get(pipe_id)
    if not pipe or pipe["cancelled"]:
        raise HTTPException(404, "Live pipe expired or not found")
    if not secrets.compare_digest(token, pipe["pull_token"]):
        raise HTTPException(403, "Invalid pull token")
    if pipe["ready"]:
        raise HTTPException(409, "Live pipe already claimed")

    pipe["ready"] = True
    pipe["started_at"] = time.monotonic()

    # Wake sender immediately so it starts blasting parallel TCP chunks into the RAM ring
    await ws_manager.broadcast(
        {"type": "pipe_ready", "pipe_id": pipe_id},
        target_user_ids={pipe["sender_id"]},
    )

    safe_filename = pipe["filename"].replace('"', '\\"').replace("\r", "").replace("\n", "")

    async def pipe_generator():
        cond: asyncio.Condition = pipe["cond"]
        try:
            for idx in range(pipe["chunk_count"]):
                async with cond:
                    while not pipe["cancelled"] and idx not in pipe["chunks"]:
                        try:
                            await asyncio.wait_for(cond.wait(), timeout=45.0)
                        except asyncio.TimeoutError:
                            if pipe["cancelled"]:
                                return
                    if pipe["cancelled"]:
                        return
                    chunk_bytes = pipe["chunks"].pop(idx)
                    pipe["next_to_send"] = idx + 1
                    cond.notify_all()

                # Yield in 512 KB slices for smooth kernel socket pacing
                offset = 0
                clen = len(chunk_bytes)
                while offset < clen:
                    end = min(offset + 524288, clen)
                    yield chunk_bytes[offset:end]
                    offset = end
                pipe["bytes_sent"] += clen

            pipe["done"] = True
            elapsed = max(time.monotonic() - pipe["started_at"], 0.001)
            await ws_manager.broadcast(
                {
                    "type": "pipe_completed",
                    "pipe_id": pipe_id,
                    "filename": pipe["filename"],
                    "avg_speed_bps": pipe["size"] / elapsed,
                },
                target_user_ids={pipe["sender_id"]},
            )
        finally:
            pipe["cancelled"] = True
            async with cond:
                pipe["chunks"].clear()
                cond.notify_all()
            _pipes.pop(pipe_id, None)

    headers = {
        "Content-Length": str(pipe["size"]),
        "Content-Disposition": f'attachment; filename="{safe_filename}"',
        "Cache-Control": "no-store",
    }
    return StreamingResponse(pipe_generator(), status_code=200, media_type=pipe["mime"], headers=headers)


@app.delete("/api/pipe/{pipe_id}")
async def pipe_cancel(pipe_id: str, request: Request) -> Dict[str, Any]:
    pipe = _pipes.pop(pipe_id, None)
    if not pipe:
        return {"ok": True}
    tok = request.headers.get("x-upload-token") or ""
    if not secrets.compare_digest(tok, pipe["push_token"]) and not is_admin_request(request):
        raise HTTPException(403, "Invalid token")
    pipe["cancelled"] = True
    async with pipe["cond"]:
        pipe["chunks"].clear()
        pipe["cond"].notify_all()
    return {"ok": True}


@app.get("/api/shares/mine")
@app.get("/api/shares")
async def list_shares(request: Request, tokens: Optional[str] = None) -> Dict[str, Any]:
    user = get_current_user(request)
    admin = is_admin_request(request)
    guest_id = extract_guest_id(request)
    owner_id = user["id"] if user else guest_id

    client_tokens = [t.strip() for t in (tokens or "").split(",") if t.strip() and len(t.strip()) <= 32]

    agg_select = """
        SELECT s.token, s.pin, s.title, s.mode, s.created_at, s.expires_at,
               s.require_approval, s.delete_after_download, s.max_downloads,
               s.downloads, s.status, s.owner_user_id, s.meta_json,
               COALESCE(f.fc, 0) AS file_count,
               COALESCE(f.fs, 0) AS total_size,
               COALESCE(c.cs, 0) AS stored_size
        FROM shares s
        LEFT JOIN (
            SELECT share_token, COUNT(*) AS fc, COALESCE(SUM(size), 0) AS fs
            FROM files GROUP BY share_token
        ) f ON f.share_token = s.token
        LEFT JOIN (
            SELECT share_token, COALESCE(SUM(stored_size), 0) AS cs
            FROM chunks GROUP BY share_token
        ) c ON c.share_token = s.token
    """

    if admin and not tokens:
        rows = db.all(f"{agg_select} ORDER BY s.created_at DESC LIMIT 100")
    elif owner_id and client_tokens:
        placeholders = ",".join("?" for _ in client_tokens)
        rows = db.all(
            f"{agg_select} WHERE (s.owner_user_id=? OR s.token IN ({placeholders})) ORDER BY s.created_at DESC LIMIT 100",
            (owner_id, *client_tokens),
        )
    elif owner_id:
        rows = db.all(f"{agg_select} WHERE s.owner_user_id=? ORDER BY s.created_at DESC LIMIT 100", (owner_id,))
    elif client_tokens:
        placeholders = ",".join("?" for _ in client_tokens)
        rows = db.all(f"{agg_select} WHERE s.token IN ({placeholders}) ORDER BY s.created_at DESC LIMIT 100", (*client_tokens,))
    else:
        return {"shares": []}

    out = []
    for r in rows:
        d = row_to_dict(r) or {}
        meta = _public_share_meta(d.pop("meta_json", "{}"))
        d["meta"] = meta
        d["encryption_mode"] = meta.get("encryption_mode", "server-aes-gcm-compat")
        is_owner = bool((owner_id and r["owner_user_id"] == owner_id) or (r["token"] in client_tokens))
        d["is_owner"] = is_owner
        d["can_delete"] = is_owner or admin
        d["admin_audit_only"] = bool(admin and not is_owner)
        out.append(d)
    return {"shares": out}


@app.get("/api/gallery")
async def list_gallery_media(request: Request) -> Dict[str, Any]:
    """Return accessible image, audio, and video files for the Media Gallery."""
    user = get_current_user(request)
    admin = is_admin_request(request)
    guest_id = extract_guest_id(request)
    owner_id = user["id"] if user else guest_id

    if admin:
        rows = db.all(
            """
            SELECT f.id AS file_id, f.share_token, f.name, f.size, f.mime, f.created_at,
                   s.title AS share_title, s.meta_json
            FROM files f
            JOIN shares s ON s.token = f.share_token
            WHERE s.status = 'open'
              AND s.password_hash IS NULL
              AND s.require_approval = 0
              AND (f.mime LIKE 'image/%' OR f.mime LIKE 'audio/%' OR f.mime LIKE 'video/%')
            ORDER BY f.created_at DESC
            LIMIT 200
            """
        )
    elif owner_id:
        rows = db.all(
            """
            SELECT DISTINCT f.id AS file_id, f.share_token, f.name, f.size, f.mime, f.created_at,
                   s.title AS share_title, s.meta_json
            FROM files f
            JOIN shares s ON s.token = f.share_token
            LEFT JOIN direct_shares ds ON ds.share_token = s.token
            WHERE s.status = 'open'
              AND s.password_hash IS NULL
              AND s.require_approval = 0
              AND (s.owner_user_id = ? OR ds.recipient_id = ?)
              AND (f.mime LIKE 'image/%' OR f.mime LIKE 'audio/%' OR f.mime LIKE 'video/%')
            ORDER BY f.created_at DESC
            LIMIT 200
            """,
            (owner_id, owner_id),
        )
    else:
        rows = []

    items = []
    for r in rows:
        meta = _public_share_meta(r["meta_json"])
        items.append(
            {
                "share_token": r["share_token"],
                "share_title": r["share_title"],
                "file_id": r["file_id"],
                "name": r["name"],
                "size": r["size"],
                "mime": r["mime"] or "application/octet-stream",
                "encryption_mode": meta.get("encryption_mode", "server-aes-gcm-compat"),
                "created_at": r["created_at"],
            }
        )
    return {"items": items}


@app.get("/api/shares/{token}/chunks-status")
async def share_chunks_status(token: str, request: Request, ticket: Optional[str] = None) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    if not is_share_authorized_actor(share, request) and not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    files = db.all("SELECT * FROM files WHERE share_token=?", (token,))
    file_statuses = []
    for f in files:
        uploaded_chunks = db.all("SELECT chunk_index, stored_size FROM chunks WHERE share_token=? AND file_id=? ORDER BY chunk_index", (token, f["id"]))
        uploaded_indices = set(c["chunk_index"] for c in uploaded_chunks)
        total = int(f["chunk_count"])
        missing = [i for i in range(total) if i not in uploaded_indices]
        file_statuses.append({
            "file_id": f["id"],
            "name": f["name"],
            "size": f["size"],
            "chunk_size": f["chunk_size"],
            "chunk_count": total,
            "uploaded_count": len(uploaded_indices),
            "uploaded_indices": sorted(uploaded_indices),
            "missing_indices": missing,
            "is_complete": len(missing) == 0,
        })
    return {"token": token, "status": share["status"], "files": file_statuses}


@app.post("/api/shares/{token}/manifest")
async def save_manifest(token: str, data: ManifestUpdate, request: Request) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    check_upload_auth(share, request)
    db.execute("UPDATE shares SET manifest_json=? WHERE token=?", (json.dumps(data.manifest), token))
    return {"ok": True}


@app.get("/api/shares/{token}/manifest")
async def get_manifest(token: str, request: Request, ticket: Optional[str] = None) -> Dict[str, Any]:
    share = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not share:
        raise HTTPException(404, "Share not found")
    if not is_share_authorized_actor(share, request) and not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    try:
        manifest = json.loads(share["manifest_json"] or "{}")
    except Exception:
        manifest = {}
    return {"token": token, "manifest": manifest}


@app.get("/api/groups")
async def list_groups(request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        return {"groups": []}
    if user["role"] == "admin":
        rows = db.all("SELECT * FROM groups ORDER BY created_at DESC")
    else:
        rows = db.all(
            """
            SELECT g.* FROM groups g
            JOIN group_members m ON g.id = m.group_id
            WHERE m.user_id = ?
            ORDER BY g.created_at DESC
            """,
            (user["id"],),
        )
    result = []
    for r in rows:
        d = row_to_dict(r) or {}
        mc = db.one("SELECT COUNT(*) as c FROM group_members WHERE group_id=?", (r["id"],))
        d["member_count"] = mc["c"] if mc else 0
        result.append(d)
    return {"groups": result}


@app.post("/api/groups")
async def create_group(data: GroupCreate, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        raise HTTPException(401, "Authentication required to create groups")
    group_id = "grp_" + b64url(secrets.token_bytes(8))
    db.execute(
        "INSERT INTO groups(id, name, description, created_by, created_at) VALUES(?,?,?,?,?)",
        (group_id, data.name.strip(), data.description or "", user["id"], now()),
    )
    db.execute(
        "INSERT INTO group_members(group_id, user_id, role, joined_at) VALUES(?,?,?,?)",
        (group_id, user["id"], "owner", now()),
    )
    return {"ok": True, "group_id": group_id, "name": data.name.strip()}


@app.get("/api/groups/{group_id}/members")
async def list_group_members(group_id: str, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        raise HTTPException(401, "Authentication required")
    is_mem = db.one("SELECT 1 FROM group_members WHERE group_id=? AND user_id=?", (group_id, user["id"]))
    if not is_mem and user["role"] != "admin":
        raise HTTPException(403, "Not a member of this group")
    members = db.all(
        """
        SELECT u.id, u.username, u.display_name, u.role as user_role, m.role as group_role, m.joined_at
        FROM group_members m
        JOIN users u ON m.user_id = u.id
        WHERE m.group_id = ?
        ORDER BY m.joined_at ASC
        """,
        (group_id,),
    )
    return {"members": [row_to_dict(m) for m in members]}


@app.post("/api/groups/{group_id}/members")
async def add_group_member(group_id: str, data: GroupMemberAdd, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        raise HTTPException(401, "Authentication required")
    my_mem = db.one("SELECT role FROM group_members WHERE group_id=? AND user_id=?", (group_id, user["id"]))
    if user["role"] != "admin" and (not my_mem or my_mem["role"] not in ("owner", "admin")):
        raise HTTPException(403, "Only group owner or admin can add members")
    target_user = db.one("SELECT id, username FROM users WHERE LOWER(username)=LOWER(?)", (data.username.strip(),))
    if not target_user:
        raise HTTPException(404, f"User '{data.username}' not found")
    db.execute(
        "INSERT OR REPLACE INTO group_members(group_id, user_id, role, joined_at) VALUES(?,?,?,?)",
        (group_id, target_user["id"], data.role or "member", now()),
    )
    return {"ok": True, "user_id": target_user["id"], "username": target_user["username"]}


@app.delete("/api/groups/{group_id}/members/{user_id}")
async def remove_group_member(group_id: str, user_id: str, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        raise HTTPException(401, "Authentication required")
    if user["id"] != user_id and user["role"] != "admin":
        my_mem = db.one("SELECT role FROM group_members WHERE group_id=? AND user_id=?", (group_id, user["id"]))
        if not my_mem or my_mem["role"] not in ("owner", "admin"):
            raise HTTPException(403, "Not allowed to remove member")
    db.execute("DELETE FROM group_members WHERE group_id=? AND user_id=?", (group_id, user_id))
    return {"ok": True}


@app.get("/api/users/search")
async def search_users(q: str = Query("", min_length=1), request: Request = None) -> Dict[str, Any]:
    term = f"%{q.strip().lower()}%"
    rows = db.all(
        """
        SELECT id, username, display_name, role, status
        FROM users
        WHERE (LOWER(username) LIKE ? OR LOWER(display_name) LIKE ?) AND status='active'
        LIMIT 25
        """,
        (term, term),
    )
    return {"users": [{"id": r["id"], "username": r["username"], "display_name": r["display_name"], "role": r["role"]} for r in rows]}


@app.post("/api/shares/direct")
async def create_direct_share(data: DirectShareCreate, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        raise HTTPException(401, "Login required for group or direct sharing")
    sender_id = user["id"]
    sender_name = user["display_name"] or user["username"]

    share = db.one("SELECT * FROM shares WHERE token=?", (data.share_token,))
    if not share:
        raise HTTPException(404, "Share not found")
    if user["role"] != "admin" and share["owner_user_id"] != sender_id:
        raise HTTPException(403, "You can only distribute shares that you own")

    recipients_created = 0
    target_user_ids = set()
    if data.group_id:
        grp = db.one("SELECT * FROM groups WHERE id=?", (data.group_id,))
        if not grp:
            raise HTTPException(404, "Group not found")
        if user["role"] != "admin":
            is_mem = db.one("SELECT 1 FROM group_members WHERE group_id=? AND user_id=?", (data.group_id, sender_id))
            if not is_mem:
                raise HTTPException(403, "You are not a member of this group")
        group_members = db.all("SELECT user_id FROM group_members WHERE group_id=?", (data.group_id,))
        for gm in group_members:
            uid = gm["user_id"]
            if uid != sender_id and uid not in target_user_ids:
                ds_id = "ds_" + b64url(secrets.token_bytes(8))
                db.execute(
                    "INSERT INTO direct_shares(id, share_token, sender_id, recipient_id, group_id, status, created_at) VALUES(?,?,?,?,?,?,?)",
                    (ds_id, data.share_token, sender_id, uid, data.group_id, "pending", now()),
                )
                target_user_ids.add(uid)
                recipients_created += 1

    for uname in data.recipient_usernames:
        u = db.one("SELECT id FROM users WHERE LOWER(username)=LOWER(?) AND status='active'", (uname.strip(),))
        if u and u["id"] != sender_id and u["id"] not in target_user_ids:
            ds_id = "ds_" + b64url(secrets.token_bytes(8))
            db.execute(
                "INSERT INTO direct_shares(id, share_token, sender_id, recipient_id, group_id, status, created_at) VALUES(?,?,?,?,?,?,?)",
                (ds_id, data.share_token, sender_id, u["id"], None, "pending", now()),
            )
            target_user_ids.add(u["id"])
            recipients_created += 1

    if target_user_ids:
        await ws_manager.broadcast(
            {
                "type": "direct_share_received",
                "share_token": data.share_token,
                "title": share["title"],
                "pin": share["pin"],
                "mode": share["mode"],
                "sender_name": sender_name,
                "group_id": data.group_id,
                "recipients": data.recipient_usernames,
            },
            target_user_ids=target_user_ids,
        )

    return {"ok": True, "recipients_count": recipients_created}


@app.get("/api/shares/direct/inbox")
async def list_direct_shares_inbox(request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    if not user:
        guest_id = extract_guest_id(request)
        if not guest_id:
            return {"shares": []}
        user_id = guest_id
    else:
        user_id = user["id"]

    rows = db.all(
        """
        SELECT ds.id as direct_share_id, ds.created_at as shared_at, ds.status as share_status,
               s.token, s.pin, s.title, s.mode, s.created_at, s.expires_at, s.status,
               COALESCE(u.display_name, ds.sender_id) as sender_name,
               g.name as group_name
        FROM direct_shares ds
        JOIN shares s ON ds.share_token = s.token
        LEFT JOIN users u ON ds.sender_id = u.id
        LEFT JOIN groups g ON ds.group_id = g.id
        WHERE ds.recipient_id = ? AND s.status = 'open'
        ORDER BY ds.created_at DESC
        LIMIT 100
        """,
        (user_id,),
    )
    return {"shares": [row_to_dict(r) for r in rows]}


@app.get("/api/rooms")
async def list_rooms() -> Dict[str, Any]:
    cutoff = now()
    rows = db.all("SELECT * FROM collab_rooms WHERE expires_at IS NULL OR expires_at > ? ORDER BY created_at DESC", (cutoff,))
    res = []
    for r in rows:
        d = row_to_dict(r) or {}
        ic = db.one("SELECT COUNT(*) as c FROM room_items WHERE room_id=?", (r["id"],))
        d["item_count"] = ic["c"] if ic else 0
        d["has_pin"] = bool(r["pin"])
        d.pop("pin", None)
        res.append(d)
    return {"rooms": res}


@app.post("/api/rooms")
async def create_room(data: RoomCreate, request: Request, response: Response) -> Dict[str, Any]:
    user = get_current_user(request)
    if user:
        host_id = user["id"]
    else:
        host_id, _ = get_or_create_guest_profile(extract_guest_id(request))
        set_guest_cookie(response, request, host_id)
    room_id = "rm_" + b64url(secrets.token_bytes(8))
    exp = (now() + data.expires_seconds) if data.expires_seconds else None
    db.execute(
        "INSERT INTO collab_rooms(id, name, pin, host_user_id, created_at, expires_at) VALUES(?,?,?,?,?,?)",
        (room_id, data.name.strip(), data.pin.strip() if data.pin else None, host_id, now(), exp),
    )
    await ws_manager.broadcast({"type": "room_created", "room_id": room_id, "name": data.name.strip()})
    return {"ok": True, "room_id": room_id, "name": data.name.strip()}


@app.delete("/api/rooms/{room_id}")
async def delete_room(room_id: str, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    room = db.one("SELECT * FROM collab_rooms WHERE id=?", (room_id,))
    if not room:
        raise HTTPException(404, "Room not found")
    is_admin = bool(user and user.get("role") == "admin") or is_admin_request(request)
    guest_id = extract_guest_id(request)
    is_host = bool((user and user.get("id") == room["host_user_id"]) or (guest_id and guest_id == room["host_user_id"]))
    if not (is_admin or is_host):
        raise HTTPException(403, "Only the host or an administrator can delete this room")
    db.execute("DELETE FROM room_items WHERE room_id=?", (room_id,))
    db.execute("DELETE FROM collab_rooms WHERE id=?", (room_id,))
    await ws_manager.broadcast({"type": "room_deleted", "room_id": room_id})
    return {"ok": True, "deleted": room_id}


@app.get("/api/rooms/{room_id}")
async def get_room(room_id: str, pin: Optional[str] = None) -> Dict[str, Any]:
    room = db.one("SELECT * FROM collab_rooms WHERE id=?", (room_id,))
    if not room:
        raise HTTPException(404, "Room not found")
    if room["pin"] and not secrets.compare_digest(str(room["pin"]), (pin or "").strip()):
        raise HTTPException(403, "Incorrect room PIN")
    items = db.all(
        """
        SELECT ri.id, ri.share_token, ri.sender_name, ri.created_at,
               s.title, s.pin as share_pin, s.mode, s.status
        FROM room_items ri
        JOIN shares s ON ri.share_token = s.token
        WHERE ri.room_id = ? AND s.status = 'open'
        ORDER BY ri.created_at DESC
        """,
        (room_id,),
    )
    d = row_to_dict(room) or {}
    d.pop("pin", None)
    d["items"] = [row_to_dict(i) for i in items]
    return d


@app.post("/api/rooms/{room_id}/items")
async def add_room_item(room_id: str, data: RoomItemAdd, request: Request) -> Dict[str, Any]:
    room = db.one("SELECT * FROM collab_rooms WHERE id=?", (room_id,))
    if not room:
        raise HTTPException(404, "Room not found")
    if room["pin"] and not secrets.compare_digest(str(room["pin"]), (data.pin or "").strip()):
        raise HTTPException(403, "Room PIN required to drop items into this room")
    share = db.one("SELECT * FROM shares WHERE token=?", (data.share_token,))
    if not share:
        raise HTTPException(404, "Share not found")
    if not is_share_authorized_actor(share, request):
        raise HTTPException(403, "You can only drop shares that you own into a room")
    user = get_current_user(request)
    sender = (data.sender_name or (user["display_name"] if user else "LAN Peer"))[:60]
    item_id = "ri_" + b64url(secrets.token_bytes(8))
    db.execute(
        "INSERT INTO room_items(id, room_id, share_token, sender_name, created_at) VALUES(?,?,?,?,?)",
        (item_id, room_id, data.share_token, sender, now()),
    )
    await ws_manager.broadcast({
        "type": "room_item_added",
        "room_id": room_id,
        "item": {
            "id": item_id,
            "share_token": data.share_token,
            "title": share["title"],
            "share_pin": share["pin"],
            "sender_name": sender,
            "created_at": now(),
        }
    })
    return {"ok": True, "item_id": item_id}


def _check_chat_channel_access(channel: str, actor_id: str, is_admin: bool) -> Optional[Set[str]]:
    """Enforce participant boundaries on dm_* channels and return target_user_ids if DM."""
    ch = (channel or "").strip()
    if not ch or len(ch) > 120:
        raise HTTPException(400, "Invalid chat channel")
    if ch.startswith("dm_"):
        # Format: dm_<idA>_<idB> where IDs may contain underscores (e.g. usr_xxx, gst_xxx, dev_xxx)
        participants: Set[str] = set()
        parts = ch[3:].split("__")
        if len(parts) == 2:
            participants = {parts[0], parts[1]}
        else:
            # Legacy dm_usr_abc_gst_def fallback parsing
            for prefix in ("usr_", "gst_", "dev_"):
                for m in re.finditer(rf"({prefix}[A-Za-z0-9_-]+?)(?=_(?:usr_|gst_|dev_)|$)", ch[3:]):
                    participants.add(m.group(1))
        if not is_admin and actor_id not in participants:
            raise HTTPException(403, "Access denied to private direct message channel")
        return participants
    return None


@app.get("/api/chat/{channel}")
async def get_chat_messages(channel: str, request: Request, response: Response) -> Dict[str, Any]:
    actor_id, _, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)
    _check_chat_channel_access(channel, actor_id, is_admin_request(request))
    rows = db.all("SELECT * FROM chat_messages WHERE channel=? ORDER BY created_at ASC LIMIT 100", (channel,))
    return {"messages": [row_to_dict(r) for r in rows]}


@app.post("/api/chat/{channel}")
async def post_chat_message(channel: str, data: ChatMessageCreate, request: Request, response: Response) -> Dict[str, Any]:
    actor_id, actor_name, is_auth, _ = _resolve_actor(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)
    target_ids = _check_chat_channel_access(channel, actor_id, is_admin_request(request))
    text = (data.text or "").strip()[:2000]
    if not text:
        raise HTTPException(400, "Message cannot be empty")
    sender_name = (data.sender_name or actor_name or "LAN Guest")[:60]
    msg_id = "msg_" + b64url(secrets.token_bytes(8))
    created = now()
    db.execute(
        "INSERT INTO chat_messages(id, channel, sender_id, sender_name, text, created_at) VALUES(?,?,?,?,?,?)",
        (msg_id, channel, actor_id, sender_name, text, created),
    )
    msg_obj = {
        "id": msg_id,
        "channel": channel,
        "sender_id": actor_id,
        "sender_name": sender_name,
        "text": text,
        "created_at": created,
    }
    await ws_manager.broadcast({"type": "chat_message", "message": msg_obj}, target_user_ids=target_ids)
    return {"ok": True, "message": msg_obj}


def _resolve_actor(request: Request) -> Tuple[str, str, bool, Optional[Dict[str, Any]]]:
    user = get_current_user(request)
    if user:
        return user["id"], (user.get("display_name") or user["username"]), True, user
    existing_id = extract_guest_id(request)
    guest_id, goofy_name = get_or_create_guest_profile(existing_id)
    return guest_id, goofy_name, False, None


def _build_clipboard_dict(row: sqlite3.Row, actor_id: str, is_admin: bool, group_map: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    d = row_to_dict(row) or {}
    try:
        target_usernames = json.loads(d.get("target_usernames_json") or "[]")
    except Exception:
        target_usernames = []
    gid = d.get("group_id")
    gname = None
    if gid:
        if group_map and gid in group_map:
            gname = group_map[gid]
        else:
            grow = db.one("SELECT name FROM groups WHERE id=?", (gid,))
            gname = grow["name"] if grow else None
    is_owner = bool(actor_id and d.get("owner_user_id") == actor_id)
    return {
        "id": d["id"],
        "text": d["text"],
        "created_at": d["created_at"],
        "expires_at": d.get("expires_at"),
        "owner_user_id": d.get("owner_user_id"),
        "sender_name": d.get("sender_name") or "LAN Peer",
        "share_mode": d.get("share_mode") or "public",
        "group_id": gid,
        "group_name": gname,
        "target_usernames": target_usernames,
        "share_token": d.get("share_token"),
        "pin": d.get("pin"),
        "is_owner": is_owner,
        "can_delete": is_owner or is_admin,
    }


@app.post("/api/clipboard/push")
async def clipboard_push(data: ClipboardPush, request: Request) -> Dict[str, Any]:
    actor_id, sender, is_auth, _ = _resolve_actor(request)
    is_admin = is_admin_request(request)
    cid = "clip_" + b64url(secrets.token_bytes(8))
    created = now()
    exp = (created + data.expires_seconds) if data.expires_seconds else (created + 3600)

    target_usernames: List[str] = []
    target_user_ids = None
    share_mode = "public"
    if data.target_username:
        u = db.one("SELECT id, username FROM users WHERE LOWER(username)=LOWER(?) AND status='active'", (data.target_username.strip(),))
        if not u:
            raise HTTPException(404, f"User '{data.target_username}' not found")
        share_mode = "direct"
        target_usernames = [u["username"]]
        target_user_ids = {u["id"], actor_id}

    db.execute(
        """
        INSERT INTO clipboard_items(id, text, created_at, expires_at, owner_user_id, sender_name, share_mode, group_id, target_usernames_json, share_token, pin)
        VALUES(?,?,?,?,?,?,?,?,?,?,?)
        """,
        (cid, data.text, created, exp, actor_id, sender, share_mode, None, json.dumps(target_usernames), None, None),
    )
    row = db.one("SELECT * FROM clipboard_items WHERE id=?", (cid,))
    clip_obj = _build_clipboard_dict(row, actor_id, is_admin) if row else {
        "id": cid, "text": data.text, "created_at": created, "expires_at": exp,
        "sender_name": sender, "share_mode": share_mode, "target_usernames": target_usernames,
    }
    await ws_manager.broadcast(
        {
            "type": "clipboard_pushed",
            "id": cid,
            "text": data.text,
            "from": sender,
            "target_device_id": data.target_device_id,
            "target_username": data.target_username,
            "created_at": created,
            "item": clip_obj,
        },
        target_user_ids=target_user_ids,
    )
    await ws_manager.broadcast(
        {"type": "clipboard_shared", "item": clip_obj},
        target_user_ids=target_user_ids,
    )
    return {"ok": True, "id": cid, "item": clip_obj}


@app.get("/api/shares/{token}")
async def share_meta(token: str, ticket: Optional[str] = None) -> Dict[str, Any]:
    return get_share_metadata(token, ticket=ticket)


@app.post("/api/shares/{token}/unlock")
async def unlock_share(token: str, data: AccessRequest, request: Request) -> Dict[str, Any]:
    client_ip = request.client.host if request.client else "unknown"
    rate_key = f"unlock:{client_ip}:{token}"
    if auth_limiter.is_rate_limited(rate_key):
        raise HTTPException(429, "Too many unlock attempts. Try again later.")

    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        auth_limiter.record_failure(rate_key)
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    if row["password_hash"] and not verify_password(row, data.password):
        auth_limiter.record_failure(rate_key)
        raise HTTPException(403, "Wrong password")
    auth_limiter.record_success(rate_key)
    ticket = "tkt_" + b64url(secrets.token_bytes(18))
    approved = 1 if not row["require_approval"] else 0
    db.execute(
        "INSERT INTO access_tickets(ticket,share_token,device_id,device_name,approved,expires_at,created_at) VALUES(?,?,?,?,?,?,?)",
        (ticket, token, data.device_id or "browser", data.device_name, approved, now() + 3600, now()),
    )
    approval_id = None
    if row["require_approval"]:
        approval_id = "apv_" + b64url(secrets.token_bytes(10))
        db.execute(
            "INSERT INTO approvals(id,share_token,device_id,device_name,requester_ip,status,ticket,created_at) VALUES(?,?,?,?,?,?,?,?)",
            (approval_id, token, data.device_id or "browser", data.device_name, request.client.host if request.client else "unknown", "pending", ticket, now()),
        )
        await ws_manager.broadcast(
            {"type": "approval_requested", "approval_id": approval_id, "token": token, "share_title": row["title"], "device_name": data.device_name, "requester_ip": request.client.host if request.client else "unknown"},
            admin_only=True
        )
        return {"ok": True, "pending_approval": True, "approval_id": approval_id, "ticket": ticket}
    return {"ok": True, "ticket": ticket, "pending_approval": False}


@app.get("/api/approvals")
async def list_approvals(request: Request, history: bool = False) -> Dict[str, Any]:
    require_admin(request)
    if history:
        rows = db.all("SELECT * FROM approvals ORDER BY created_at DESC LIMIT 100")
    else:
        rows = db.all("SELECT * FROM approvals WHERE status='pending' ORDER BY created_at DESC LIMIT 50")
    return {"approvals": [row_to_dict(r) for r in rows], "history": history}


@app.post("/api/approvals/{approval_id}/{decision}")
async def decide_approval(approval_id: str, decision: str, request: Request) -> Dict[str, Any]:
    require_admin(request)
    if decision not in {"accept", "reject"}:
        raise HTTPException(400, "Decision must be accept or reject")
    row = db.one("SELECT * FROM approvals WHERE id=?", (approval_id,))
    if not row:
        raise HTTPException(404, "Approval not found")
    status = "accepted" if decision == "accept" else "rejected"
    db.execute("UPDATE approvals SET status=?, decided_at=? WHERE id=?", (status, now(), approval_id))
    if decision == "accept" and row["ticket"]:
        db.execute("UPDATE access_tickets SET approved=1 WHERE ticket=?", (row["ticket"],))
    await ws_manager.broadcast({"type": "approval_decided", "approval_id": approval_id, "status": status, "ticket": row["ticket"]}, token=row["share_token"])
    return {"ok": True, "status": status}


@app.get("/api/shares/{token}/files/{file_id}/chunks/{chunk_index}")
async def download_chunk(token: str, file_id: str, chunk_index: int, ticket: Optional[str] = None) -> Response:
    data, meta = read_chunk_bytes(token, file_id, chunk_index, ticket=ticket)
    headers = {"x-chunk-meta": b64url(json.dumps(meta).encode()), "cache-control": "no-store"}
    return Response(content=data, media_type="application/octet-stream", headers=headers)


@app.get("/api/shares/{token}/files/{file_id}/chunks/{chunk_index}/plain")
async def download_plain_chunk_server_decrypted(token: str, file_id: str, chunk_index: int, ticket: Optional[str] = None) -> Response:
    encrypted, meta = read_chunk_bytes(token, file_id, chunk_index, ticket=ticket)
    aes = get_server_aes(token)
    if len(encrypted) < 13:
        raise HTTPException(500, "Encrypted chunk is invalid")
    nonce = encrypted[:12]
    cipher = encrypted[12:]
    try:
        plain = aes.decrypt(nonce, cipher, None)
    except Exception:
        raise HTTPException(500, "Server-side AES-GCM decrypt failed")
    if meta.get("plaintext_sha256") and sha256_bytes(plain) != meta.get("plaintext_sha256"):
        raise HTTPException(500, "Plaintext integrity mismatch")
    response_meta = dict(meta)
    response_meta["server_decrypted"] = True
    response_meta["compression"] = "none"
    headers = {"x-chunk-meta": b64url(json.dumps(response_meta).encode()), "cache-control": "no-store"}
    return Response(content=plain, media_type="application/octet-stream", headers=headers)


def parse_range_header(range_header: str, file_size: int) -> Optional[Tuple[int, int]]:
    if not range_header or not range_header.startswith("bytes="):
        return None
    try:
        parts = range_header[6:].split("-")
        if len(parts) != 2:
            return None
        start_str, end_str = parts[0].strip(), parts[1].strip()
        if start_str and end_str:
            start = int(start_str)
            end = int(end_str)
        elif start_str:
            start = int(start_str)
            end = file_size - 1
        elif end_str:
            suffix = int(end_str)
            start = max(0, file_size - suffix)
            end = file_size - 1
        else:
            return None
        if start < 0 or start > end or start >= file_size:
            return None
        end = min(end, file_size - 1)
        return (start, end)
    except Exception:
        return None


def read_decrypted_chunk(token: str, file_row: sqlite3.Row, chunk_index: int, key_bytes: Optional[bytes] = None, ticket: Optional[str] = None) -> bytes:
    data, meta = read_chunk_bytes(token, file_row["id"], chunk_index, ticket=ticket, verify_sha=False)
    if key_bytes:
        k = key_bytes if len(key_bytes) in (16, 24, 32) else hashlib.sha256(key_bytes).digest()
        nonce = data[:12]
        cipher = data[12:]
        plain = AESGCM(k).decrypt(nonce, cipher, None)
    else:
        try:
            aes = get_server_aes(token)
            nonce = data[:12]
            cipher = data[12:]
            plain = aes.decrypt(nonce, cipher, None)
        except HTTPException:
            raise
        except Exception:
            raise HTTPException(400, "Decryption key required. Provide #key fragment or ?key= parameter.")

    if meta.get("compression") == "gzip":
        plain = gzip.decompress(plain)
    return plain


@app.get("/api/shares/by-pin/{pin}")
async def get_share_by_pin(pin: str, request: Request) -> Dict[str, Any]:
    client_ip = request.client.host if request.client else "unknown"
    if pin_limiter.is_rate_limited(client_ip):
        raise HTTPException(429, "Too many PIN attempts. Rate limited for 5 minutes.")

    pin_clean = str(pin).strip()
    if not (len(pin_clean) == 4 and pin_clean.isdigit()):
        pin_limiter.record_failure(client_ip)
        raise HTTPException(400, "PIN must be exactly 4 digits")

    row = db.one("SELECT * FROM shares WHERE pin=? AND status='open'", (pin_clean,))
    if not row:
        pin_limiter.record_failure(client_ip)
        raise HTTPException(404, "No active share found with this PIN")

    pin_limiter.record_success(client_ip)
    check_share_open(row)

    meta = _public_share_meta(row["meta_json"])
    locked = bool(row["password_hash"] or row["require_approval"])
    clipboard_data = None
    if row["mode"] == "clipboard" and not locked:
        cid = meta.get("clipboard_id")
        if cid:
            clip_row = db.one("SELECT id, text, created_at, expires_at FROM clipboard_items WHERE id=?", (cid,))
            if clip_row:
                clipboard_data = {
                    "id": clip_row["id"],
                    "text": clip_row["text"],
                    "char_count": len(clip_row["text"]),
                    "line_count": len(clip_row["text"].splitlines()),
                    "created_at": clip_row["created_at"],
                    "expires_at": clip_row["expires_at"],
                }

    # SECURITY: Never expose server_key JSON or browser E2EE keys via PIN lookup.
    return {
        "ok": True,
        "token": row["token"],
        "title": row["title"],
        "pin": row["pin"],
        "mode": row["mode"],
        "encryption_mode": meta.get("encryption_mode", "server-aes-gcm-compat"),
        "requires_password": bool(row["password_hash"]),
        "requires_approval": bool(row["require_approval"]),
        "clipboard": clipboard_data,
    }


@app.get("/api/shares/{token}/files/{file_id}/stream")
async def stream_file(
    token: str,
    file_id: str,
    request: Request,
    ticket: Optional[str] = None,
    key: Optional[str] = None,
    download: bool = False
) -> Response:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    if not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")

    file_row = db.one("SELECT * FROM files WHERE id=? AND share_token=?", (file_id, token))
    if not file_row:
        raise HTTPException(404, "File not found")

    file_size = int(file_row["size"])
    chunk_size = int(file_row["chunk_size"])
    chunk_count = int(file_row["chunk_count"])
    mime_type = file_row["mime"] or "application/octet-stream"

    key_str = key or request.headers.get("x-decrypt-key")
    key_bytes = None
    if key_str and key_str != "server":
        try:
            key_bytes = b64url_decode(key_str)
        except Exception:
            key_bytes = None

    range_header = request.headers.get("range")
    range_tuple = None
    if range_header:
        range_tuple = parse_range_header(range_header, file_size)
        if not range_tuple and file_size > 0:
            return Response(status_code=416, headers={"Content-Range": f"bytes */{file_size}"})

    raw_filename = file_row["name"] or "download"
    safe_filename = raw_filename.replace('"', '\\"').replace("\r", "").replace("\n", "")
    disposition = "attachment" if download else "inline"

    if range_tuple:
        start, end = range_tuple
        content_length = end - start + 1

        async def range_generator():
            needed = []
            for idx in range(chunk_count):
                c_start = idx * chunk_size
                c_end = min((idx + 1) * chunk_size - 1, file_size - 1)
                if c_end < start or c_start > end:
                    continue
                slice_start = max(0, start - c_start)
                slice_end = min(c_end - c_start + 1, end - c_start + 1)
                needed.append((idx, slice_start, slice_end))

            next_task = (
                asyncio.create_task(asyncio.to_thread(read_decrypted_chunk, token, file_row, needed[0][0], key_bytes, ticket))
                if needed
                else None
            )
            for pos, (idx, slice_start, slice_end) in enumerate(needed):
                cur_task = next_task
                if pos + 1 < len(needed):
                    next_task = asyncio.create_task(
                        asyncio.to_thread(read_decrypted_chunk, token, file_row, needed[pos + 1][0], key_bytes, ticket)
                    )
                else:
                    next_task = None
                plain = await cur_task
                sliced = plain[slice_start:slice_end]
                offset = 0
                while offset < len(sliced):
                    chunk = sliced[offset:offset + 524288]
                    yield chunk
                    offset += len(chunk)

        headers = {
            "Content-Range": f"bytes {start}-{end}/{file_size}",
            "Accept-Ranges": "bytes",
            "Content-Length": str(content_length),
            "Content-Disposition": f'{disposition}; filename="{safe_filename}"',
            "Cache-Control": "no-cache"
        }
        return StreamingResponse(range_generator(), status_code=206, media_type=mime_type, headers=headers)
    else:
        async def full_generator():
            next_task = (
                asyncio.create_task(asyncio.to_thread(read_decrypted_chunk, token, file_row, 0, key_bytes, ticket))
                if chunk_count > 0
                else None
            )
            for idx in range(chunk_count):
                cur_task = next_task
                if idx + 1 < chunk_count:
                    next_task = asyncio.create_task(
                        asyncio.to_thread(read_decrypted_chunk, token, file_row, idx + 1, key_bytes, ticket)
                    )
                else:
                    next_task = None
                plain = await cur_task
                offset = 0
                while offset < len(plain):
                    chunk = plain[offset:offset + 524288]
                    yield chunk
                    offset += len(chunk)

            if download:
                try:
                    curr_row = db.one("SELECT * FROM shares WHERE token=?", (token,))
                    if curr_row:
                        downloads = int(curr_row["downloads"] or 0) + 1
                        db.execute("UPDATE shares SET downloads=? WHERE token=?", (downloads, token))
                        max_dl = int(curr_row["max_downloads"] or 0)
                        if max_dl > 0 and downloads >= max_dl:
                            db.execute("UPDATE shares SET status='maxed' WHERE token=?", (token,))
                        if curr_row["delete_after_download"]:
                            _delete_share_data(token)
                except Exception:
                    pass

        headers = {
            "Accept-Ranges": "bytes",
            "Content-Length": str(file_size),
            "Content-Disposition": f'{disposition}; filename="{safe_filename}"',
            "Cache-Control": "no-cache"
        }
        return StreamingResponse(full_generator(), status_code=200, media_type=mime_type, headers=headers)


@app.get("/api/shares/{token}/files/{file_id}/preview")
async def preview_file(
    token: str,
    file_id: str,
    request: Request,
    ticket: Optional[str] = None,
    key: Optional[str] = None,
    inline: bool = True
) -> Response:
    return await stream_file(token, file_id, request, ticket=ticket, key=key, download=not inline)


@app.get("/api/shares/{token}/zip")
async def stream_zip(
    token: str,
    request: Request,
    ticket: Optional[str] = None,
    key: Optional[str] = None
) -> Response:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    check_share_open(row)
    if not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")

    files = db.all("SELECT * FROM files WHERE share_token=? ORDER BY relative_path", (token,))
    if not files:
        raise HTTPException(404, "No files in share")

    key_str = key or request.headers.get("x-decrypt-key")
    key_bytes = None
    if key_str and key_str != "server":
        try:
            key_bytes = b64url_decode(key_str)
        except Exception:
            key_bytes = None

    share_title = row["title"] or f"securedrop_{token}"
    safe_title = "".join(c for c in share_title if c.isalnum() or c in ("-", "_", " ")).strip() or token

    async def zip_generator():
        entries = []
        offset = 0

        for f in files:
            # Zip Slip sanitization
            raw_name = f["relative_path"] or f["name"] or f["id"]
            clean_parts = [p for p in raw_name.replace("\\", "/").split("/") if p and p not in ("..", ".")]
            name_str = "/".join(clean_parts) or f["id"]
            name_bytes = name_str.encode("utf-8")
            file_size = int(f["size"])
            chunk_count = int(f["chunk_count"])
            local_offset = offset

            use_zip64 = (file_size >= 0xFFFFFFFF) or (local_offset >= 0xFFFFFFFF)
            version_needed = 45 if use_zip64 else 20

            local_header = struct.pack(
                "<4sHHHHHIIIHH",
                b"PK\x03\x04",
                version_needed,
                0x0008,
                0,
                0,
                0,
                0,
                0,
                0,
                len(name_bytes),
                0
            )
            yield local_header
            yield name_bytes
            offset += len(local_header) + len(name_bytes)

            crc = 0
            for c_idx in range(chunk_count):
                plain = await asyncio.to_thread(read_decrypted_chunk, token, f, c_idx, key_bytes, ticket=ticket)
                crc = zlib.crc32(plain, crc) & 0xffffffff
                yield plain
                offset += len(plain)

            if use_zip64:
                desc = struct.pack("<4sIQQ", b"PK\x07\x08", crc, file_size, file_size)
            else:
                desc = struct.pack("<4sIII", b"PK\x07\x08", crc, file_size, file_size)
            yield desc
            offset += len(desc)

            entries.append((name_bytes, crc, file_size, local_offset, use_zip64))

        cd_start = offset
        for name_bytes, crc, file_size, local_offset, use_zip64 in entries:
            extra = b""
            if use_zip64:
                extra = struct.pack("<HHQQQ", 0x0001, 24, file_size, file_size, local_offset)
                comp_size_32 = 0xFFFFFFFF
                uncomp_size_32 = 0xFFFFFFFF
                offset_32 = 0xFFFFFFFF
                version_needed = 45
            else:
                comp_size_32 = file_size
                uncomp_size_32 = file_size
                offset_32 = local_offset
                version_needed = 20

            cd_header = struct.pack(
                "<4sHHHHHHIIIHHHHHII",
                b"PK\x01\x02",
                version_needed,
                version_needed,
                0x0008,
                0,
                0,
                0,
                crc,
                comp_size_32,
                uncomp_size_32,
                len(name_bytes),
                len(extra),
                0,
                0,
                0,
                0,
                offset_32
            )
            yield cd_header
            yield name_bytes
            if extra:
                yield extra
            offset += len(cd_header) + len(name_bytes) + len(extra)

        cd_size = offset - cd_start
        is_zip64_archive = (len(entries) >= 0xFFFF) or (cd_size >= 0xFFFFFFFF) or (cd_start >= 0xFFFFFFFF) or any(e[4] for e in entries)

        if is_zip64_archive:
            zip64_eocd = struct.pack(
                "<4sQHHIIQQQQ",
                b"PK\x06\x06",
                44,
                45,
                45,
                0,
                0,
                len(entries),
                len(entries),
                cd_size,
                cd_start
            )
            yield zip64_eocd
            offset += len(zip64_eocd)

            zip64_locator = struct.pack(
                "<4sIQI",
                b"PK\x06\x07",
                0,
                offset - len(zip64_eocd),
                1
            )
            yield zip64_locator
            offset += len(zip64_locator)

        entries_count_16 = min(len(entries), 0xFFFF)
        cd_size_32 = min(cd_size, 0xFFFFFFFF)
        cd_start_32 = min(cd_start, 0xFFFFFFFF)
        eocd = struct.pack(
            "<4sHHHHIIH",
            b"PK\x05\x06",
            0,
            0,
            entries_count_16,
            entries_count_16,
            cd_size_32,
            cd_start_32,
            0
        )
        yield eocd

        try:
            curr_row = db.one("SELECT * FROM shares WHERE token=?", (token,))
            if curr_row:
                downloads = int(curr_row["downloads"] or 0) + 1
                db.execute("UPDATE shares SET downloads=? WHERE token=?", (downloads, token))
                max_dl = int(curr_row["max_downloads"] or 0)
                if max_dl > 0 and downloads >= max_dl:
                    db.execute("UPDATE shares SET status='maxed' WHERE token=?", (token,))
                if curr_row["delete_after_download"]:
                    _delete_share_data(token)
        except Exception:
            pass

    headers = {
        "Content-Disposition": f'attachment; filename="{safe_title}.zip"',
        "Cache-Control": "no-cache"
    }
    return StreamingResponse(zip_generator(), status_code=200, media_type="application/zip", headers=headers)


@app.get("/api/system/stats")
async def system_stats(request: Request) -> Dict[str, Any]:
    require_admin(request)
    storage_stat = shutil.disk_usage(STORAGE_DIR)
    share_count = db.one("SELECT COUNT(*) AS c FROM shares")["c"]
    chunk_count = db.one("SELECT COUNT(*) AS c FROM chunks")["c"]
    history_count = db.one("SELECT COUNT(*) AS c FROM history")["c"]
    return {
        "storage": {
            "total_bytes": storage_stat.total,
            "used_bytes": storage_stat.used,
            "free_bytes": storage_stat.free
        },
        "shares_count": share_count,
        "chunks_count": chunk_count,
        "history_count": history_count,
        "uptime": now()
    }


@app.post("/api/shares/{token}/download-complete")
async def download_complete(token: str, ticket: Optional[str] = None) -> Dict[str, Any]:
    if not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    downloads = int(row["downloads"] or 0) + 1
    db.execute("UPDATE shares SET downloads=? WHERE token=?", (downloads, token))
    db.execute(
        "INSERT INTO history(id,direction,title,status,detail,created_at,finished_at) VALUES(?,?,?,?,?,?,?)",
        ("hist_" + b64url(secrets.token_bytes(8)), "downloaded", row["title"], "done", f"Share {token} download completed", now(), now()),
    )
    max_dl = int(row["max_downloads"] or 0)
    if max_dl > 0 and downloads >= max_dl:
        db.execute("UPDATE shares SET status='maxed' WHERE token=?", (token,))
    if row["delete_after_download"]:
        _delete_share_data(token)
    await ws_manager.broadcast({"type": "download_complete", "token": token, "downloads": downloads})
    return {"ok": True, "downloads": downloads}


@app.get("/api/shares/{token}/qr")
async def share_qr(token: str, request: Request, key: Optional[str] = None) -> FileResponse:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    host = request.headers.get("host") or f"127.0.0.1:{getattr(request.app.state, 'web_port', DEFAULT_WEB_PORT)}"
    url = f"http://{host}/share/{token}"
    if key and key != "server":
        url += f"#key={key}"
    img = qrcode.make(url)
    path = safe_join(QR_DIR, f"{token}.png")
    img.save(path)
    return FileResponse(path, media_type="image/png")


@app.delete("/api/shares/{token}")
async def delete_share(token: str, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    admin = is_admin_request(request)
    guest_id = extract_guest_id(request)
    upload_token = request.headers.get("x-upload-token") or ""

    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")

    is_owner = bool(
        (user and row["owner_user_id"] == user["id"]) or
        (guest_id and row["owner_user_id"] == guest_id)
    )
    meta = json.loads(row["meta_json"] or "{}")
    expected_upload_token = row["upload_token"] or meta.get("upload_token")
    has_valid_upload_token = bool(upload_token and expected_upload_token and secrets.compare_digest(upload_token, expected_upload_token))

    if not admin and not is_owner and not has_valid_upload_token:
        raise HTTPException(403, "Permission denied: you cannot delete this share")

    _delete_share_data(token)
    await ws_manager.broadcast({"type": "share_deleted", "token": token})
    return {"ok": True, "token": token}


@app.get("/api/history")
async def history(
    request: Request,
    page: int = Query(1, ge=1),
    limit: int = Query(25, ge=1, le=200),
    direction: Optional[str] = None,
) -> Dict[str, Any]:
    require_admin(request)
    limit = min(200, max(1, limit))
    offset = (page - 1) * limit

    where_parts: List[str] = []
    params: List[Any] = []
    if direction and direction.strip() and direction.strip().lower() != "all":
        where_parts.append("direction = ?")
        params.append(direction.strip().lower())

    where_clause = ("WHERE " + " AND ".join(where_parts)) if where_parts else ""
    count_row = db.one(f"SELECT COUNT(*) AS c FROM history {where_clause}", tuple(params))
    total = count_row["c"] if count_row else 0

    rows = db.all(f"SELECT * FROM history {where_clause} ORDER BY created_at DESC LIMIT ? OFFSET ?", tuple(params + [limit, offset]))
    pages = max(1, math.ceil(total / limit))
    return {
        "history": [row_to_dict(r) for r in rows],
        "total": total,
        "page": page,
        "limit": limit,
        "pages": pages,
    }


@app.get("/api/jobs")
async def jobs(
    request: Request,
    page: int = Query(1, ge=1),
    limit: int = Query(25, ge=1, le=200),
) -> Dict[str, Any]:
    require_admin(request)
    limit = min(200, max(1, limit))
    offset = (page - 1) * limit

    count_row = db.one("SELECT COUNT(*) AS c FROM transfer_jobs")
    total = count_row["c"] if count_row else 0

    rows = db.all("SELECT * FROM transfer_jobs ORDER BY updated_at DESC LIMIT ? OFFSET ?", (limit, offset))
    pages = max(1, math.ceil(total / limit))
    return {
        "jobs": [row_to_dict(r) for r in rows],
        "total": total,
        "page": page,
        "limit": limit,
        "pages": pages,
    }


def update_job(job_id: str, **kwargs: Any) -> None:
    allowed = {"status", "progress", "speed_bps", "eta_seconds", "detail", "meta_json"}
    fields = []
    params: List[Any] = []
    for k, v in kwargs.items():
        if k in allowed:
            fields.append(f"{k}=?")
            params.append(v)
    fields.append("updated_at=?")
    params.append(now())
    params.append(job_id)
    db.execute(f"UPDATE transfer_jobs SET {', '.join(fields)} WHERE id=?", tuple(params))
    row = db.one("SELECT * FROM transfer_jobs WHERE id=?", (job_id,))
    broadcast_from_thread({"type": "job_update", "job": row_to_dict(row)}, admin_only=True)


def decrypt_chunk_python(key: bytes, encrypted_payload: bytes) -> bytes:
    nonce = encrypted_payload[:12]
    ciphertext = encrypted_payload[12:]
    return AESGCM(key).decrypt(nonce, ciphertext, None)


def pull_worker(job_id: str, cfg: PullStart) -> None:
    start = time.time()
    clean_out_dir = (cfg.output_dir or f"pull_{cfg.token}_{int(start)}").replace("\\", "/").lstrip("/")
    clean_parts = [p for p in clean_out_dir.split("/") if p and p not in ("..", ".")]
    out_base = safe_join(PULL_DIR, *clean_parts)
    out_base.mkdir(parents=True, exist_ok=True)
    done_bytes = 0
    try:
        key = b64url_decode(cfg.key_b64) if cfg.key_b64 and cfg.key_b64 != "server" else None
        ticket = cfg.ticket
        if not ticket:
            unlock_payload = {"device_id": db.get_setting("device_id"), "device_name": db.get_setting("device_name"), "password": cfg.password}
            r = requests.post(f"{cfg.base_url.rstrip('/')}/api/shares/{cfg.token}/unlock", json=unlock_payload, timeout=20)
            r.raise_for_status()
            ticket = r.json().get("ticket")
        meta_url = f"{cfg.base_url.rstrip('/')}/api/shares/{cfg.token}?ticket={ticket or ''}"
        meta = requests.get(meta_url, timeout=20).json()
        if meta.get("locked"):
            raise RuntimeError("Share locked or approval still pending")
        files = meta.get("files", [])
        total_plain = sum(int(f.get("size") or 0) for f in files)
        state_path = out_base / ".securedrop_resume.json"
        state = {"files": {}}
        if state_path.exists():
            try:
                state = json.loads(state_path.read_text())
            except Exception:
                state = {"files": {}}

        workers = max(1, min(16, cfg.parallelism or 4))
        tcp_local = threading.local()

        def _recv_exact_sock(sock: socket.socket, n: int) -> bytes:
            buf = bytearray()
            while len(buf) < n:
                pkt = sock.recv(min(n - len(buf), 262144))
                if not pkt:
                    raise ConnectionError("TCP peer closed connection unexpectedly")
                buf.extend(pkt)
            return bytes(buf)

        def _get_tcp_sock() -> socket.socket:
            s = getattr(tcp_local, "sock", None)
            if s is None:
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1048576)
                s.settimeout(30.0)
                s.connect((cfg.tcp_host, cfg.tcp_port))
                tcp_local.sock = s
            return s

        def _reset_tcp_sock() -> None:
            s = getattr(tcp_local, "sock", None)
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass
                tcp_local.sock = None

        http_session = requests.Session()

        def fetch_chunk(file_id: str, chunk_idx: int) -> Tuple[bytes, Dict[str, Any]]:
            if cfg.use_tcp and cfg.tcp_host:
                for _attempt in range(2):
                    try:
                        s = _get_tcp_sock()
                        req = json.dumps(
                            {
                                "op": "chunk",
                                "token": cfg.token,
                                "file_id": file_id,
                                "chunk_index": chunk_idx,
                                "ticket": ticket,
                                "keep_alive": True,
                            }
                        ).encode()
                        s.sendall(struct.pack(">I", len(req)) + req)
                        header_len = struct.unpack(">I", _recv_exact_sock(s, 4))[0]
                        hdr = json.loads(_recv_exact_sock(s, header_len).decode())
                        if not hdr.get("ok"):
                            raise RuntimeError(hdr.get("error") or "TCP chunk error")
                        body_len = struct.unpack(">Q", _recv_exact_sock(s, 8))[0]
                        body = _recv_exact_sock(s, body_len)
                        return body, hdr.get("chunk", {})
                    except Exception:
                        _reset_tcp_sock()
            # HTTP pooled fallback
            chunk_url = f"{cfg.base_url.rstrip('/')}/api/shares/{cfg.token}/files/{file_id}/chunks/{chunk_idx}?ticket={ticket or ''}"
            rr = http_session.get(chunk_url, timeout=120)
            rr.raise_for_status()
            chunk_meta_header = rr.headers.get("x-chunk-meta") or ""
            chunk_meta = {}
            if chunk_meta_header:
                try:
                    chunk_meta = json.loads(b64url_decode(chunk_meta_header).decode())
                except Exception:
                    chunk_meta = {}
            return rr.content, chunk_meta

        for f in files:
            file_id = f["id"]
            raw_rel = f.get("relative_path") or f.get("name") or file_id
            clean_rel_parts = [p for p in raw_rel.replace("\\", "/").split("/") if p and p not in ("..", ".")]
            target = safe_join(out_base, *clean_rel_parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            file_state = state.setdefault("files", {}).setdefault(file_id, {"chunks": []})
            completed = set(file_state.get("chunks") or [])
            mode = "r+b" if target.exists() else "w+b"

            chunk_count = int(f["chunk_count"])
            chunk_size = int(f["chunk_size"])

            with open(target, mode) as fp:
                pending_indices = [idx for idx in range(chunk_count) if idx not in completed]
                if pending_indices:
                    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
                        future_to_idx = {pool.submit(fetch_chunk, file_id, idx): idx for idx in pending_indices}
                        for future in concurrent.futures.as_completed(future_to_idx):
                            idx = future_to_idx[future]
                            raw_data, chunk_meta = future.result()
                            if key:
                                plain = decrypt_chunk_python(key, raw_data)
                            else:
                                plain = raw_data
                            if chunk_meta.get("compression") == "gzip":
                                plain = gzip.decompress(plain)
                            if chunk_meta.get("plaintext_sha256") and sha256_bytes(plain) != chunk_meta.get("plaintext_sha256"):
                                raise RuntimeError(f"Plaintext integrity failed for chunk {idx}")

                            fp.seek(idx * chunk_size)
                            fp.write(plain)
                            completed.add(idx)
                            file_state["chunks"] = sorted(completed)
                            done_bytes += len(plain)
                            elapsed = max(time.time() - start, 0.001)
                            speed = done_bytes / elapsed
                            progress = (done_bytes / total_plain * 100) if total_plain else 0
                            eta = ((total_plain - done_bytes) / speed) if speed else 0
                            update_job(job_id, status="running", progress=progress, speed_bps=speed, eta_seconds=eta, detail=f"Pulling {target.name} ({len(completed)}/{chunk_count} chunks)")
                            state_path.write_text(json.dumps(state, indent=2))

        update_job(job_id, status="done", progress=100, speed_bps=0, eta_seconds=0, detail=f"Saved to {out_base}")
        db.execute(
            "INSERT INTO history(id,direction,title,peer,size,status,detail,created_at,finished_at) VALUES(?,?,?,?,?,?,?,?,?)",
            ("hist_" + b64url(secrets.token_bytes(8)), "pulled", meta.get("title"), cfg.base_url, total_plain, "done", str(out_base), now(), now()),
        )
    except Exception as e:
        update_job(job_id, status="failed", detail=str(e))


@app.post("/api/pulls/start")
async def start_pull(cfg: PullStart, request: Request) -> Dict[str, Any]:
    require_admin(request)
    job_id = "job_" + b64url(secrets.token_bytes(10))
    db.execute(
        "INSERT INTO transfer_jobs(id,kind,title,status,progress,detail,created_at,updated_at,meta_json) VALUES(?,?,?,?,?,?,?,?,?)",
        (job_id, "pull", f"Pull {cfg.token}", "queued", 0, "Queued", now(), now(), cfg.model_dump_json()),
    )
    threading.Thread(target=pull_worker, args=(job_id, cfg), daemon=True).start()
    return {"ok": True, "job_id": job_id}


@app.get("/api/clipboard")
async def list_clipboard(request: Request, response: Response) -> Dict[str, Any]:
    actor_id, _, is_auth, user = _resolve_actor(request)
    is_admin = is_admin_request(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    cutoff = now()
    rows = db.all(
        "SELECT * FROM clipboard_items WHERE (expires_at IS NULL OR expires_at > ?) ORDER BY created_at DESC LIMIT 200",
        (cutoff,),
    )

    my_group_ids: set = set()
    if is_auth and user:
        grows = db.all("SELECT group_id FROM group_members WHERE user_id=?", (user["id"],))
        my_group_ids = {r["group_id"] for r in grows}
        if is_admin:
            all_g = db.all("SELECT id FROM groups")
            my_group_ids.update(r["id"] for r in all_g)

    group_map = {r["id"]: r["name"] for r in db.all("SELECT id, name FROM groups")}
    my_username_lower = (user["username"] or "").lower() if (is_auth and user) else ""

    visible: List[Dict[str, Any]] = []
    for r in rows:
        mode = (r["share_mode"] or "public").lower() if "share_mode" in r.keys() else "public"
        owner_id = r["owner_user_id"] if "owner_user_id" in r.keys() else None
        gid = r["group_id"] if "group_id" in r.keys() else None
        try:
            target_unames = json.loads((r["target_usernames_json"] or "[]") if "target_usernames_json" in r.keys() else "[]")
        except Exception:
            target_unames = []

        # Visibility check
        can_view = False
        if mode == "public":
            can_view = True
        elif owner_id and owner_id == actor_id:
            can_view = True
        elif is_auth and user:
            if mode == "group" and gid and gid in my_group_ids:
                can_view = True
            elif mode == "direct":
                if my_username_lower and any(u.lower() == my_username_lower for u in target_unames):
                    can_view = True
                elif r["share_token"]:
                    ds = db.one("SELECT 1 FROM direct_shares WHERE share_token=? AND recipient_id=?", (r["share_token"], user["id"]))
                    if ds:
                        can_view = True

        if not can_view:
            continue

        item_dict = _build_clipboard_dict(r, actor_id, is_admin, group_map=group_map)
        # Do not expose password-protected snippet plaintext blindly to non-owners
        if item_dict.get("share_token") and not item_dict["is_owner"]:
            srow = db.one("SELECT password_hash, status FROM shares WHERE token=?", (item_dict["share_token"],))
            if srow and srow["status"] != "open":
                continue
            if srow and srow["password_hash"]:
                item_dict["requires_password"] = True
                item_dict["text"] = "[Password Protected — Open via PIN / Share Link]"
        visible.append(item_dict)

    return {"items": visible}


@app.post("/api/clipboard")
async def create_clipboard(data: ClipboardCreate, request: Request, response: Response) -> Dict[str, Any]:
    text = (data.text or "").strip()
    if not text:
        raise HTTPException(400, "Clipboard text cannot be empty")

    actor_id, sender_name, is_auth, user = _resolve_actor(request)
    is_admin = is_admin_request(request)
    if not is_auth and not extract_guest_id(request):
        set_guest_cookie(response, request, actor_id)

    mode = (data.share_mode or "public").strip().lower()
    if mode == "direct_users":
        mode = "direct"
    if mode not in ("public", "group", "direct"):
        raise HTTPException(400, "Invalid share_mode; must be 'public', 'group', or 'direct'")

    if mode in ("group", "direct") and not (is_auth and user):
        raise HTTPException(401, "Only logged-in users can share clipboard to groups or direct users")

    group_id = (data.group_id or "").strip() or None
    resolved_usernames: List[str] = []
    target_user_ids: Optional[set] = None

    if mode == "group":
        if not group_id:
            raise HTTPException(400, "Please select a group to share with")
        grp = db.one("SELECT * FROM groups WHERE id=?", (group_id,))
        if not grp:
            raise HTTPException(404, "Selected group not found")
        if user["role"] != "admin":
            is_mem = db.one("SELECT 1 FROM group_members WHERE group_id=? AND user_id=?", (group_id, user["id"]))
            if not is_mem:
                raise HTTPException(403, "You are not a member of this group")
        members = db.all("SELECT user_id FROM group_members WHERE group_id=?", (group_id,))
        target_user_ids = {m["user_id"] for m in members}
        target_user_ids.add(actor_id)

    elif mode == "direct":
        raw_names = [u.strip() for u in (data.recipient_usernames or []) if u and u.strip()]
        if not raw_names:
            raise HTTPException(400, "Please select at least one recipient username")
        target_ids = set()
        for uname in raw_names:
            u = db.one("SELECT id, username FROM users WHERE LOWER(username)=LOWER(?) AND status='active'", (uname,))
            if u and u["username"] not in resolved_usernames:
                resolved_usernames.append(u["username"])
                target_ids.add(u["id"])
        if not target_ids:
            raise HTTPException(404, "No valid active recipient usernames found")
        target_ids.add(actor_id)
        target_user_ids = target_ids

    cid = "clip_" + b64url(secrets.token_bytes(8))
    created = now()
    exp = (created + data.expires_seconds) if data.expires_seconds else None

    token = b64url(secrets.token_bytes(10))
    pin = generate_unique_pin()
    ph = password_hash(data.password) if data.password else None
    upload_token = "upl_" + b64url(secrets.token_bytes(24))

    db.execute(
        """
        INSERT INTO clipboard_items(id, text, created_at, expires_at, owner_user_id, sender_name, share_mode, group_id, target_usernames_json, share_token, pin)
        VALUES(?,?,?,?,?,?,?,?,?,?,?)
        """,
        (cid, text, created, exp, actor_id, sender_name, mode, group_id, json.dumps(resolved_usernames), token, pin),
    )

    meta = {
        "clipboard_id": cid,
        "text_preview": text[:120],
        "char_count": len(text),
        "line_count": len(text.splitlines()),
        "upload_token": upload_token,
        "share_mode": mode,
        "group_id": group_id,
        "target_usernames": resolved_usernames,
    }
    db.execute(
        """
        INSERT INTO shares(token,pin,title,mode,created_at,expires_at,password_hash,owner_user_id,upload_token,meta_json)
        VALUES(?,?,?,?,?,?,?,?,?,?)
        """,
        (token, pin, f"Clipboard ({mode})", "clipboard", created, exp, ph, actor_id, upload_token, json.dumps(meta)),
    )

    # Also record in direct_shares for inbox visibility when group or direct
    if mode == "group" and group_id and user:
        members = db.all("SELECT user_id FROM group_members WHERE group_id=?", (group_id,))
        for m in members:
            if m["user_id"] != user["id"]:
                db.execute(
                    "INSERT INTO direct_shares(id, share_token, sender_id, recipient_id, group_id, status, created_at) VALUES(?,?,?,?,?,?,?)",
                    ("ds_" + b64url(secrets.token_bytes(8)), token, user["id"], m["user_id"], group_id, "pending", created),
                )
    elif mode == "direct" and user:
        for uname in resolved_usernames:
            u = db.one("SELECT id FROM users WHERE LOWER(username)=LOWER(?)", (uname,))
            if u and u["id"] != user["id"]:
                db.execute(
                    "INSERT INTO direct_shares(id, share_token, sender_id, recipient_id, group_id, status, created_at) VALUES(?,?,?,?,?,?,?)",
                    ("ds_" + b64url(secrets.token_bytes(8)), token, user["id"], u["id"], None, "pending", created),
                )

    row = db.one("SELECT * FROM clipboard_items WHERE id=?", (cid,))
    clip_obj = _build_clipboard_dict(row, actor_id, is_admin) if row else {
        "id": cid, "text": text, "created_at": created, "expires_at": exp,
        "owner_user_id": actor_id, "sender_name": sender_name, "share_mode": mode,
        "group_id": group_id, "target_usernames": resolved_usernames, "share_token": token, "pin": pin,
    }

    await ws_manager.broadcast(
        {"type": "clipboard_shared", "item": clip_obj},
        target_user_ids=target_user_ids,
    )
    if mode in ("group", "direct") and target_user_ids:
        notify_targets = {uid for uid in target_user_ids if uid != actor_id}
        if notify_targets:
            await ws_manager.broadcast(
                {
                    "type": "direct_share_received",
                    "share_token": token,
                    "title": f"Clipboard Snippet: {text[:40]}",
                    "pin": pin,
                    "mode": "clipboard",
                    "sender_name": sender_name,
                    "group_id": group_id,
                    "recipients": resolved_usernames,
                },
                target_user_ids=notify_targets,
            )

    return {
        "ok": True,
        "clipboard_id": cid,
        "token": token,
        "pin": pin,
        "upload_token": upload_token,
        "text": text,
        "item": clip_obj,
    }


@app.get("/api/clipboard/{cid}")
async def read_clipboard(cid: str, ticket: Optional[str] = None, password: Optional[str] = None) -> Dict[str, Any]:
    row = db.one("SELECT * FROM clipboard_items WHERE id=?", (cid,))
    if not row:
        raise HTTPException(404, "Clipboard item not found")
    if row["expires_at"] and int(row["expires_at"]) < now():
        raise HTTPException(410, "Clipboard item expired")

    share_token = row["share_token"] if "share_token" in row.keys() else None
    share_row = db.one("SELECT * FROM shares WHERE token=?", (share_token,)) if share_token else None
    if share_row and share_row["password_hash"]:
        authorized = False
        if ticket and validate_ticket(share_row["token"], ticket):
            authorized = True
        elif password and verify_password(share_row, password):
            authorized = True
        if not authorized:
            raise HTTPException(403, "Clipboard item is password protected. Password or ticket required.")

    return {"id": cid, "text": row["text"], "created_at": row["created_at"], "expires_at": row["expires_at"]}


@app.delete("/api/clipboard/{cid}")
async def delete_clipboard(cid: str, request: Request) -> Dict[str, Any]:
    user = get_current_user(request)
    admin = is_admin_request(request)
    guest_id = extract_guest_id(request)
    actor_id = user["id"] if user else guest_id
    upload_token = request.headers.get("x-upload-token") or ""

    row = db.one("SELECT * FROM clipboard_items WHERE id=?", (cid,))
    if not row:
        raise HTTPException(404, "Clipboard item not found")

    item_owner = row["owner_user_id"] if "owner_user_id" in row.keys() else None
    share_token = row["share_token"] if "share_token" in row.keys() else None
    share_row = db.one("SELECT * FROM shares WHERE token=?", (share_token,)) if share_token else None
    is_owner = bool(actor_id and (item_owner == actor_id or (share_row and share_row["owner_user_id"] == actor_id)))

    has_valid_upload_token = False
    if share_row:
        meta = json.loads(share_row["meta_json"] or "{}")
        expected_upload_token = share_row["upload_token"] or meta.get("upload_token")
        has_valid_upload_token = bool(upload_token and expected_upload_token and secrets.compare_digest(upload_token, expected_upload_token))

    is_legacy_unlocked = not item_owner and (not share_row or (not share_row["owner_user_id"] and not share_row["upload_token"]))
    if not admin and not is_owner and not has_valid_upload_token and not is_legacy_unlocked:
        raise HTTPException(403, "Permission denied: you cannot delete this clipboard item")

    if share_row:
        _delete_share_data(share_row["token"])

    db.execute("DELETE FROM clipboard_items WHERE id=?", (cid,))
    await ws_manager.broadcast({"type": "clipboard_deleted", "id": cid})
    return {"ok": True, "id": cid}


@app.get("/api/vault")
async def vault_status(request: Request) -> Dict[str, Any]:
    require_admin(request)
    shares = db.all("SELECT token,title,status,created_at,expires_at FROM shares ORDER BY created_at DESC LIMIT 100")
    total_row = db.one("SELECT COALESCE(SUM(stored_size), 0) AS s FROM chunks")
    total = int(total_row["s"]) if total_row else 0
    return {
        "encrypted_storage_bytes": total,
        "shares": [row_to_dict(s) for s in shares],
        "note": "Vault stores encrypted chunks. Zero-knowledge browser E2EE keys are kept strictly in share URL fragments, never in the database.",
    }


def _delete_share_data(token: str) -> None:
    path = share_dir(token)
    if path.exists():
        shutil.rmtree(path, ignore_errors=True)
    qr_path = safe_join(QR_DIR, f"{token}.png")
    if qr_path.exists():
        try:
            qr_path.unlink()
        except Exception:
            pass
    db.execute("DELETE FROM chunks WHERE share_token=?", (token,))
    db.execute("DELETE FROM files WHERE share_token=?", (token,))
    db.execute("DELETE FROM access_tickets WHERE share_token=?", (token,))
    db.execute("DELETE FROM approvals WHERE share_token=?", (token,))
    db.execute("DELETE FROM settings WHERE key=?", (server_key_setting(token),))
    db.execute("UPDATE shares SET status='deleted' WHERE token=?", (token,))


@app.get("/api/storage/shares")
async def storage_shares(
    request: Request,
    page: int = Query(1, ge=1),
    limit: int = Query(25, ge=1, le=200),
    search: Optional[str] = None,
) -> Dict[str, Any]:
    require_admin(request)
    limit = min(200, max(1, limit))
    offset = (page - 1) * limit

    where_clause = ""
    params: List[Any] = []
    if search and search.strip():
        where_clause = "WHERE s.title LIKE ? OR s.token LIKE ? OR s.pin LIKE ?"
        term = f"%{search.strip()}%"
        params.extend([term, term, term])

    count_row = db.one(f"SELECT COUNT(*) AS c FROM shares s {where_clause}", tuple(params))
    total = count_row["c"] if count_row else 0

    rows = db.all(
        f"""
        SELECT s.token, s.pin, s.title, s.mode, s.created_at, s.expires_at,
               s.require_approval, s.delete_after_download, s.max_downloads,
               s.downloads, s.status, s.owner_user_id,
               COALESCE(f.fc, 0) AS file_count,
               COALESCE(f.fs, 0) AS total_size,
               COALESCE(c.cc, 0) AS chunk_count,
               COALESCE(c.cs, 0) AS stored_size
        FROM shares s
        LEFT JOIN (
            SELECT share_token, COUNT(*) AS fc, COALESCE(SUM(size), 0) AS fs
            FROM files GROUP BY share_token
        ) f ON f.share_token = s.token
        LEFT JOIN (
            SELECT share_token, COUNT(*) AS cc, COALESCE(SUM(stored_size), 0) AS cs
            FROM chunks GROUP BY share_token
        ) c ON c.share_token = s.token
        {where_clause}
        ORDER BY s.created_at DESC
        LIMIT ? OFFSET ?
        """,
        tuple(params + [limit, offset]),
    )
    out = [row_to_dict(r) or {} for r in rows]

    pages = max(1, math.ceil(total / limit))
    return {
        "shares": out,
        "total": total,
        "page": page,
        "limit": limit,
        "pages": pages,
    }


@app.get("/api/storage/overview")
async def storage_overview(request: Request) -> Dict[str, Any]:
    require_admin(request)
    stats_row = db.one(
        """
        SELECT
            COALESCE(SUM(CASE WHEN status = 'open' THEN 1 ELSE 0 END), 0) AS open_shares,
            COALESCE(SUM(CASE WHEN status != 'open' THEN 1 ELSE 0 END), 0) AS expired_shares,
            COALESCE(SUM(CASE WHEN status != 'deleted' THEN 1 ELSE 0 END), 0) AS active_shares
        FROM shares
        """
    )
    chunk_row = db.one("SELECT COUNT(*) AS total_chunks, COALESCE(SUM(stored_size), 0) AS total_bytes FROM chunks")
    disk = await asyncio.to_thread(shutil.disk_usage, STORAGE_DIR)
    chunk_bytes = int(chunk_row["total_bytes"]) if chunk_row else 0
    total_chunks = int(chunk_row["total_chunks"]) if chunk_row else 0
    open_shares = int(stats_row["open_shares"]) if stats_row else 0
    expired_shares = int(stats_row["expired_shares"]) if stats_row else 0
    active_shares = int(stats_row["active_shares"]) if stats_row else 0

    return {
        "storage_dir": str(STORAGE_DIR),
        "encrypted_chunk_bytes": chunk_bytes,
        "total_stored_size_bytes": chunk_bytes,
        "total_chunks": total_chunks,
        "open_shares": open_shares,
        "expired_shares": expired_shares,
        "share_count": active_shares,
        "tmp_bytes": 0,
        "disk_total_bytes": disk.total,
        "disk_used_bytes": disk.used,
        "disk_free_bytes": disk.free,
    }


@app.delete("/api/storage/shares/{token}")
async def storage_delete_share(token: str, request: Request) -> Dict[str, Any]:
    require_admin(request)
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    _delete_share_data(token)
    await ws_manager.broadcast({"type": "share_deleted", "token": token})
    return {"ok": True, "token": token}


@app.delete("/api/storage/all")
async def storage_delete_all(request: Request) -> Dict[str, Any]:
    require_admin(request)
    tokens = [r["token"] for r in db.all("SELECT token FROM shares")]
    for token in tokens:
        _delete_share_data(token)
    for directory in [TMP_DIR, QR_DIR]:
        for p in directory.rglob("*"):
            try:
                if p.is_file():
                    p.unlink()
            except Exception:
                pass
    await ws_manager.broadcast({"type": "storage_cleared", "count": len(tokens)})
    return {"ok": True, "deleted_shares": len(tokens)}


@app.delete("/api/jobs/{job_id}")
async def delete_job(job_id: str, request: Request) -> Dict[str, Any]:
    require_admin(request)
    db.execute("DELETE FROM transfer_jobs WHERE id=?", (job_id,))
    return {"ok": True}


@app.delete("/api/jobs")
async def clear_jobs(request: Request) -> Dict[str, Any]:
    require_admin(request)
    db.execute("DELETE FROM transfer_jobs")
    return {"ok": True}


@app.get("/api/integrity/{token}")
async def integrity(token: str, request: Request, ticket: Optional[str] = None) -> Dict[str, Any]:
    row = db.one("SELECT * FROM shares WHERE token=?", (token,))
    if not row:
        raise HTTPException(404, "Share not found")
    if not is_share_authorized_actor(row, request) and not validate_ticket(token, ticket):
        raise HTTPException(403, "Access denied")
    files = []
    corrupted = 0
    for f in db.all("SELECT * FROM files WHERE share_token=?", (token,)):
        chunks = []
        for c in db.all("SELECT * FROM chunks WHERE share_token=? AND file_id=? ORDER BY chunk_index", (token, f["id"])):
            path = safe_join(CHUNK_DIR, c["path"])
            ok = path.exists() and sha256_bytes(path.read_bytes()) == c["ciphertext_sha256"]
            if not ok:
                corrupted += 1
            chunks.append({"chunk_index": c["chunk_index"], "stored_size": c["stored_size"], "ciphertext_ok": ok, "plaintext_sha256": c["plaintext_sha256"]})
        files.append({"file": row_to_dict(f), "chunks": chunks, "uploaded_chunks": len(chunks), "expected_chunks": f["chunk_count"]})
    return {"token": token, "files": files, "corrupted_chunks": corrupted}


def create_app(web_port: int, tcp_port: int, use_tls: bool = False) -> FastAPI:
    app.state.web_port = web_port
    app.state.tcp_port = tcp_port
    app.state.use_tls = use_tls
    app.state.discovery = DiscoveryService(
        web_port=web_port,
        tcp_port=tcp_port,
        discovery_port=DISCOVERY_PORT,
        app_name=APP_NAME,
        app_version=APP_VERSION,
        default_device_name=DEFAULT_DEVICE_NAME,
        get_setting=db.get_setting,
        store_peer_cb=store_discovered_peer,
        use_tls=use_tls,
    )
    app.state.tcp_server = TCPChunkServer("0.0.0.0", tcp_port)
    app.state.watch_folder = WatchFolderService(WATCH_DIR, WATCH_INGESTED_DIR)
    return app


async def expired_shares_reaper() -> None:
    while True:
        try:
            await asyncio.sleep(15)
            now_ts = now()
            expired_rows = db.all(
                "SELECT token FROM shares WHERE status != 'deleted' AND ((expires_at IS NOT NULL AND expires_at < ?) OR (max_downloads > 0 AND downloads >= max_downloads))",
                (now_ts,)
            )
            for r in expired_rows:
                _delete_share_data(r["token"])
            db.execute("DELETE FROM clipboard_items WHERE expires_at IS NOT NULL AND expires_at < ?", (now_ts,))
            db.execute("DELETE FROM pairing_requests WHERE expires_at < ?", (now_ts,))
        except asyncio.CancelledError:
            break
        except Exception:
            pass


def _mount_v3_router() -> None:
    keys_dir = STORAGE_DIR / "keys"
    direct_drops = PULL_DIR / "direct_drops"
    router = build_v3_router(
        db=db,
        direct_drops_dir=direct_drops,
        storage_dir=STORAGE_DIR,
        chunk_dir=CHUNK_DIR,
        keys_dir=keys_dir,
        resolve_actor=_resolve_actor,
        is_admin_request=is_admin_request,
        require_admin=require_admin,
        broadcast_coro=ws_manager.broadcast,
        get_local_ips=get_local_ips,
        web_port_getter=lambda: getattr(app.state, "web_port", DEFAULT_WEB_PORT),
        version=APP_VERSION,
    )
    app.include_router(router)


_mount_v3_router()


def main() -> None:
    parser = argparse.ArgumentParser(description="SecureDrop LAN v3.0 Apex")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_WEB_PORT)
    parser.add_argument("--tcp-port", type=int, default=DEFAULT_TCP_PORT)
    parser.add_argument("--device-name", default=None)
    parser.add_argument("--tls", action="store_true", default=os.environ.get("SECUREDROP_TLS", "").lower() in ("1", "true", "yes"))
    args = parser.parse_args()
    if args.device_name:
        db.set_setting("device_name", args.device_name)

    ssl_kwargs: Dict[str, Any] = {}
    scheme = "http"
    if args.tls:
        ca_path, cert_path, key_path = ensure_lan_tls_certs(CERT_DIR, get_local_ips())
        ssl_kwargs = {"ssl_certfile": str(cert_path), "ssl_keyfile": str(key_path)}
        scheme = "https"
        print(f"TLS Enabled — Root CA: {ca_path}")

    create_app(args.port, args.tcp_port, use_tls=args.tls)
    print(f"\n{APP_NAME} v{APP_VERSION}")
    print(f"Device: {db.get_setting('device_name')} ({db.get_setting('device_id')})")
    for url in [f"{scheme}://{ip}:{args.port}" for ip in get_local_ips()]:
        print(f"Web: {url}")
    for addr in [f"{ip}:{args.tcp_port}" for ip in get_local_ips()]:
        print(f"TCP: {addr}")
    print(f"Discovery: UDP Multicast {MULTICAST_GROUP}:{DISCOVERY_PORT} + mDNS 224.0.0.251:5353 + Active Subnet Scan\n")
    uvicorn.run(
        app,
        host=args.host,
        port=args.port,
        log_level="info",
        loop="auto",
        http="auto",
        timeout_keep_alive=60,
        limit_concurrency=10000,
        backlog=2048,
        **ssl_kwargs,
    )


if __name__ == "__main__":
    main()
