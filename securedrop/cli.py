#!/usr/bin/env python3
"""SecureDrop LAN v3.0 — Developer & Power-User CLI (`sd`).

Examples:
    ./sd send movie.mkv                      # Resumable 6x parallel Turbo TCP upload
    ./sd send movie.mkv --host http://10.0.0.5:8000 --streams 8 --lz4
    tar cf - ./src | ./sd send - --name src.tar
    ./sd recv <ram_token_or_filename>        # Download direct drop or RAM-only drop
    ./sd peers                               # Show live LAN devices & host nodes
    ./sd status                              # Host telemetry, crypto & Wi-Fi hints
    ./sd archive backup.zip                  # Inspect remote archive without downloading
    ./sd sync ./my_folder <folder_id>        # Delta-sync only changed files
"""
from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import math
import os
import sys
import time
from pathlib import Path
from typing import List

import requests


def _fmt_bytes(n: float) -> str:
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024.0:
            return f"{n:.1f} {unit}" if unit != "B" else f"{int(n)} B"
        n /= 1024.0
    return f"{n:.1f} PB"


def _fingerprint(path: Path) -> str:
    st = path.stat()
    h = hashlib.blake2b(digest_size=16)
    h.update(f"{path.name}:{st.st_size}:{int(st.st_mtime)}".encode())
    with open(path, "rb") as fp:
        h.update(fp.read(1024 * 1024))
    return h.hexdigest()


def cmd_status(args: argparse.Namespace) -> None:
    r = requests.get(f"{args.host}/api/v3/telemetry", timeout=5)
    r.raise_for_status()
    t = r.json()
    print(f"SecureDrop LAN v{t['version']}  ({args.host})")
    print(f"  Ed25519 FP   : {t['node_fingerprint']}")
    print(f"  Crypto       : hash={t['crypto']['hash_backend']} kdf={t['crypto']['kdf_backend']} codec={t['crypto']['default_compression']}")
    print(f"  Drops/Swarms : {t['direct_drops_count']} files | {t['resumable_sessions']} resumable | {t['active_swarms']} swarms | {t['ram_drops_active']} RAM drops")
    net = t.get("network") or {}
    print(f"  Network      : {net.get('hint')}")


def cmd_peers(args: argparse.Namespace) -> None:
    online = requests.get(f"{args.host}/api/discovery/online", timeout=5).json().get("devices", [])
    peers = requests.get(f"{args.host}/api/discovery/peers", timeout=5).json().get("peers", [])
    print(f"Online App Devices ({len(online)}):")
    for d in online:
        print(f"  - {d['display_name']} ({d['device_type']}/{d['browser']}) [{d['ip']}] id={d['client_id']}")
    print(f"\nDiscovered Host Nodes ({len(peers)}):")
    for p in peers:
        print(f"  - {p['name']} {p.get('urls', [''])[0]} via {p.get('discovery_method', 'multicast')}")


def cmd_send(args: argparse.Namespace) -> None:
    if args.path == "-":
        data = sys.stdin.buffer.read()
        fname = args.name or "stdin_pipe.bin"
        if args.ram:
            r = requests.post(f"{args.host}/api/v3/ram-drop/upload", params={"filename": fname}, data=data, timeout=60)
            r.raise_for_status()
            print(f"[RAM DROP] token={r.json()['token']} ({_fmt_bytes(len(data))})")
            return
        init = requests.post(f"{args.host}/api/v3/turbo/resume", json={"filename": fname, "size": len(data)}, timeout=15).json()
        tid, tok = init["transfer_id"], init["upload_token"]
        requests.put(
            f"{args.host}/api/v3/turbo/{tid}/chunk/0",
            headers={"x-upload-token": tok, "x-chunk-offset": "0"},
            data=data,
            timeout=120,
        ).raise_for_status()
        done = requests.post(f"{args.host}/api/v3/turbo/{tid}/complete", headers={"x-upload-token": tok}).json()
        print(f"[SENT] {done['saved_path']} (Merkle: {done['merkle_root'][:16]}...)")
        return

    fpath = Path(args.path).expanduser().resolve()
    if not fpath.is_file():
        sys.exit(f"File not found: {fpath}")
    size = fpath.stat().st_size

    if args.ram:
        with open(fpath, "rb") as fp:
            r = requests.post(
                f"{args.host}/api/v3/ram-drop/upload",
                params={"filename": fpath.name},
                data=fp.read(),
                timeout=120,
            )
        r.raise_for_status()
        print(f"[RAM DROP] token={r.json()['token']} ({_fmt_bytes(size)}) — zero SSD touched!")
        return

    chunk_size = args.chunk_mb * 1024 * 1024
    fp_hash = _fingerprint(fpath)
    init = requests.post(
        f"{args.host}/api/v3/turbo/resume",
        json={"filename": fpath.name, "size": size, "chunk_size": chunk_size, "fingerprint": fp_hash, "compress": args.lz4},
        timeout=15,
    )
    init.raise_for_status()
    meta = init.json()
    tid, tok = meta["transfer_id"], meta["upload_token"]
    missing: List[int] = meta["missing_chunks"]
    if meta.get("resumed"):
        print(f"[RESUME] Skipping {len(meta['completed_chunks'])} already-uploaded chunk(s)!")

    t0 = time.perf_counter()
    done_bytes = meta.get("bytes_done", 0)
    use_lz4 = False
    lz4_mod = None
    if args.lz4:
        try:
            import lz4.frame as lz4_mod  # type: ignore
            use_lz4 = bool(meta.get("auto_compress"))
        except ImportError:
            use_lz4 = False

    def send_chunk(idx: int) -> int:
        offset = idx * chunk_size
        with open(fpath, "rb") as fp:
            fp.seek(offset)
            raw = fp.read(chunk_size)
        orig_len = len(raw)
        hdrs = {"x-upload-token": tok, "x-chunk-offset": str(offset), "Content-Type": "application/octet-stream"}
        body = raw
        if use_lz4 and lz4_mod is not None:
            comp = lz4_mod.compress(raw, compression_level=0)
            if len(comp) < orig_len * 0.95:
                body = comp
                hdrs["x-compression"] = "lz4"
        r = requests.put(f"{args.host}/api/v3/turbo/{tid}/chunk/{idx}", headers=hdrs, data=body, timeout=120)
        r.raise_for_status()
        return orig_len

    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.streams)) as pool:
        for got in pool.map(send_chunk, missing):
            done_bytes += got
            elapsed = max(time.perf_counter() - t0, 0.001)
            pct = (done_bytes / size * 100) if size else 100
            sys.stdout.write(f"\r  Uploading {fpath.name}: {pct:5.1f}%  ({_fmt_bytes(done_bytes/elapsed)}/s)   ")
            sys.stdout.flush()

    print()
    fin = requests.post(f"{args.host}/api/v3/turbo/{tid}/complete", headers={"x-upload-token": tok}, timeout=30)
    fin.raise_for_status()
    res = fin.json()
    print(f"[DONE] Saved -> {res['saved_path']} | Avg {_fmt_bytes(res['avg_speed_bps'])}/s | Merkle {res['merkle_root'][:16]}...")


def cmd_recv(args: argparse.Namespace) -> None:
    target = args.target
    out_dir = Path(args.out).expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    if target.startswith("ram_"):
        r = requests.get(f"{args.host}/api/v3/ram-drop/{target}", timeout=60)
        r.raise_for_status()
        if "application/json" in r.headers.get("content-type", ""):
            print(r.json().get("text", ""))
        else:
            out_path = out_dir / target
            out_path.write_bytes(r.content)
            print(f"[SAVED] {out_path} ({_fmt_bytes(len(r.content))})")
        return

    with requests.get(f"{args.host}/api/v3/turbo/download/{target}", stream=True, timeout=120) as r:
        r.raise_for_status()
        out_path = out_dir / Path(target).name
        t0 = time.perf_counter()
        got = 0
        with open(out_path, "wb") as fp:
            for part in r.iter_content(chunk_size=1024 * 1024):
                if part:
                    fp.write(part)
                    got += len(part)
        elapsed = max(time.perf_counter() - t0, 0.001)
        print(f"[SAVED] {out_path} ({_fmt_bytes(got)} @ {_fmt_bytes(got/elapsed)}/s)")


def cmd_archive(args: argparse.Namespace) -> None:
    r = requests.get(f"{args.host}/api/v3/archive/list", params={"filename": args.filename}, timeout=30)
    r.raise_for_status()
    data = r.json()
    print(f"Archive: {data['filename']} ({data['entry_count']} entries)")
    for e in data["entries"]:
        kind = "DIR " if e["is_dir"] else "FILE"
        print(f"  [{kind}] {_fmt_bytes(e['size']):>10}  {e['name']}")


def cmd_sync(args: argparse.Namespace) -> None:
    local_dir = Path(args.dir).expanduser().resolve()
    if not local_dir.is_dir():
        sys.exit(f"Directory not found: {local_dir}")
    manifest = {}
    for p in local_dir.rglob("*"):
        if p.is_file():
            rel = str(p.relative_to(local_dir)).replace("\\", "/")
            st = p.stat()
            manifest[rel] = {
                "size": st.st_size,
                "mtime": int(st.st_mtime),
                "hash": hashlib.blake2b(p.read_bytes(), digest_size=32).hexdigest() if st.st_size <= 64 * 1024 * 1024 else None,
            }
    diff = requests.post(f"{args.host}/api/v3/sync/folders/{args.folder_id}/diff", json={"files": manifest}, timeout=30).json()
    for rel in diff.get("need_upload", []):
        body = (local_dir / rel).read_bytes()
        requests.put(f"{args.host}/api/v3/sync/folders/{args.folder_id}/file", params={"path": rel}, data=body, timeout=60).raise_for_status()
        print(f"  [↑] Uploaded {rel}")
    for rel in diff.get("need_download", []):
        out = local_dir / rel
        out.parent.mkdir(parents=True, exist_ok=True)
        r = requests.get(f"{args.host}/api/v3/sync/folders/{args.folder_id}/file", params={"path": rel}, timeout=60)
        r.raise_for_status()
        out.write_bytes(r.content)
        print(f"  [↓] Downloaded {rel}")
    print(f"[SYNC DONE] ↑{len(diff.get('need_upload', []))} ↓{len(diff.get('need_download', []))}")


def main() -> None:
    parser = argparse.ArgumentParser(prog="sd", description="SecureDrop LAN v3.0 Power CLI")
    parser.add_argument("--host", default=os.environ.get("SECUREDROP_HOST_URL", "http://127.0.0.1:8000"))
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="Show host telemetry & Wi-Fi bottleneck hints")
    sub.add_parser("peers", help="List live LAN devices & discovered host nodes")

    p_send = sub.add_parser("send", help="Send a file or stdin pipe ('-')")
    p_send.add_argument("path")
    p_send.add_argument("--name", default=None)
    p_send.add_argument("--streams", type=int, default=6)
    p_send.add_argument("--chunk-mb", type=int, default=8)
    p_send.add_argument("--lz4", action="store_true", help="Enable adaptive LZ4 compression")
    p_send.add_argument("--ram", action="store_true", help="Send as zero-SSD RAM-only ephemeral drop")

    p_recv = sub.add_parser("recv", help="Download a direct drop or RAM-only drop")
    p_recv.add_argument("target")
    p_recv.add_argument("--out", default=".")

    p_arch = sub.add_parser("archive", help="List remote archive entries without downloading")
    p_arch.add_argument("filename")

    p_sync = sub.add_parser("sync", help="Bidirectional delta-sync local folder")
    p_sync.add_argument("dir")
    p_sync.add_argument("folder_id")

    args = parser.parse_args()
    {"status": cmd_status, "peers": cmd_peers, "send": cmd_send, "recv": cmd_recv, "archive": cmd_archive, "sync": cmd_sync}[args.cmd](args)


if __name__ == "__main__":
    main()
