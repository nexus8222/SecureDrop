"""End-to-end automated verification suite for SecureDrop LAN v3.0 Apex."""
from __future__ import annotations

import base64
import hashlib
import io
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import requests

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from securedrop.crypto_v3 import (
    NodeIdentity,
    adaptive_compress,
    adaptive_decompress,
    compute_merkle_root,
    derive_session_key_x25519,
    decrypt_aes_gcm,
    encrypt_aes_gcm,
    fast_hash_bytes,
    generate_wormhole_code,
    generate_x25519_keypair,
    hash_password_v3,
    verify_password_v3,
)

BASE = "http://127.0.0.1:8000"


def check(name: str, cond: bool, detail: str = "") -> None:
    print(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" -> {detail}" if detail else ""))
    if not cond:
        raise AssertionError(f"FAILED: {name} ({detail})")


def test_crypto_unit() -> None:
    # 1. Memory-hard password hash + legacy PBKDF2 compat
    h, s = hash_password_v3("apex-secret-123")
    check("v3 memory-hard KDF hash", h.startswith(("scrypt:", "$argon2")), h[:20])
    check("v3 KDF verify OK", verify_password_v3("apex-secret-123", s, h))
    check("v3 KDF rejects wrong pw", not verify_password_v3("wrong", s, h))

    salt = "legacySalt123"
    leg = "pbkdf2:sha256:100000$" + hashlib.pbkdf2_hmac("sha256", b"oldpass", salt.encode(), 100_000).hex()
    check("v3 KDF verifies legacy PBKDF2", verify_password_v3("oldpass", salt, leg))

    # 2. Ed25519 identity sign/verify
    with tempfile.TemporaryDirectory() as td:
        nid = NodeIdentity(Path(td))
        sig = nid.sign(b"challenge-nonce")
        check("Ed25519 sign/verify OK", NodeIdentity.verify_signature(nid.public_key_b64(), b"challenge-nonce", sig))
        check("Ed25519 rejects tamper", not NodeIdentity.verify_signature(nid.public_key_b64(), b"tampered", sig))

    # 3. X25519 + HKDF + AES-256-GCM
    ap, apub = generate_x25519_keypair()
    bp, bpub = generate_x25519_keypair()
    ka = derive_session_key_x25519(ap, bpub)
    kb = derive_session_key_x25519(bp, apub)
    check("X25519 shared keys match", ka == kb)
    ct = encrypt_aes_gcm(ka, b"ultra-secret-lan-payload")
    check("AES-256-GCM decrypt OK", decrypt_aes_gcm(kb, ct) == b"ultra-secret-lan-payload")

    # 4. Adaptive LZ4 compression
    raw_txt = b"SecureDrop LAN v3 compressible log line!\n" * 500
    comp, codec = adaptive_compress(raw_txt, "app.log")
    check("LZ4 compresses text log", codec in ("lz4", "zstd") and len(comp) < len(raw_txt), f"{codec}: {len(raw_txt)}->{len(comp)}")
    check("LZ4 decompress roundtrip", adaptive_decompress(comp, codec) == raw_txt)
    media = os.urandom(4096)
    _, media_codec = adaptive_compress(media, "video.mp4")
    check("Skips compression on .mp4", media_codec == "none")

    # 5. Merkle & Wormhole code
    leaves = [fast_hash_bytes(b"\x00a"), fast_hash_bytes(b"\x00b"), fast_hash_bytes(b"\x00c")]
    r1 = compute_merkle_root(leaves)
    r2 = compute_merkle_root([leaves[0], fast_hash_bytes(b"\x00X"), leaves[2]])
    check("Merkle detects single-leaf tamper", r1 != r2)
    wh = generate_wormhole_code()
    check("Wormhole code format valid", len(wh.split("-")) == 3, wh)


def test_live_api() -> None:
    s = requests.Session()
    h = s.get(f"{BASE}/api/health").json()
    check("Health v3.0.0", h.get("version") == "3.0.0", str(h))

    tel = s.get(f"{BASE}/api/v3/telemetry").json()
    check("Telemetry OK", tel.get("version") == "3.0.0" and "node_fingerprint" in tel, str(tel["crypto"]))

    # 1. Resumable Turbo TCP v3 (.trb.state survives interrupted transfer!)
    cs = 512 * 1024
    chunks = [bytes([(i * 29 + 3) % 256]) * cs for i in range(4)]
    total = cs * 4
    fp = f"res_test_{os.getpid()}"
    init1 = s.post(f"{BASE}/api/v3/turbo/resume", json={"filename": "v3_resume_test.bin", "size": total, "chunk_size": cs, "fingerprint": fp}).json()
    tid, tok = init1["transfer_id"], init1["upload_token"]
    # Upload chunks 0 and 2, simulate Wi-Fi drop!
    for idx in (0, 2):
        r = s.put(f"{BASE}/api/v3/turbo/{tid}/chunk/{idx}", headers={"x-upload-token": tok, "x-chunk-offset": str(idx * cs)}, data=chunks[idx])
        check(f"Turbo v3 chunk {idx} uploaded", r.status_code == 200)
    # Reconnect and resume!
    init2 = s.post(f"{BASE}/api/v3/turbo/resume", json={"filename": "v3_resume_test.bin", "size": total, "chunk_size": cs, "fingerprint": fp}).json()
    check("Turbo v3 resumed cleanly", init2["resumed"] is True and init2["completed_chunks"] == [0, 2] and init2["missing_chunks"] == [1, 3], str(init2))
    # Upload missing 1 and 3 and finalize
    for idx in init2["missing_chunks"]:
        r = s.put(f"{BASE}/api/v3/turbo/{tid}/chunk/{idx}", headers={"x-upload-token": tok, "x-chunk-offset": str(idx * cs)}, data=chunks[idx])
        check(f"Turbo v3 resumed chunk {idx}", r.status_code == 200)
    done = s.post(f"{BASE}/api/v3/turbo/{tid}/complete", headers={"x-upload-token": tok}).json()
    check("Turbo v3 complete with Merkle root", done["ok"] and len(done["merkle_root"]) == 64)
    saved_path = Path(done["saved_path"])
    check("Turbo v3 byte-exact file", saved_path.read_bytes() == b"".join(chunks))

    # 2. Delta Sync Diff
    ch_hashes = [fast_hash_bytes(b"\x00" + c) for c in chunks]
    ch_hashes[1] = fast_hash_bytes(b"\x00modified-block")
    diff = s.post(f"{BASE}/api/v3/delta/diff", json={"target_filename": saved_path.name, "chunk_size": cs, "chunk_hashes": ch_hashes}).json()
    check("Delta diff detects only chunk 1 changed", diff["missing_indices"] == [1] and diff["savings_percent"] == 75.0, str(diff))

    # 3. LAN Swarm Engine
    sw = s.post(f"{BASE}/api/v3/swarm/create", json={"source_kind": "direct_drop", "filename": saved_path.name, "chunk_size": cs}).json()
    sw_id = sw["swarm_id"]
    check("Swarm join OK", s.post(f"{BASE}/api/v3/swarm/{sw_id}/join", json={"peer_id": "p1", "peer_name": "Phone"}).status_code == 200)
    check("Swarm have OK", s.post(f"{BASE}/api/v3/swarm/{sw_id}/have", json={"peer_id": "p1", "chunk_indices": [0, 1]}).json()["owned_count"] == 2)
    c0 = s.get(f"{BASE}/api/v3/swarm/{sw_id}/chunk/0")
    check("Swarm chunk 0 bytes verified", c0.status_code == 200 and c0.content == chunks[0])

    # Cleanup direct drop file
    saved_path.unlink(missing_ok=True)

    # 4. RAM-Only Ephemeral Burn-After-Read Drop
    ram = s.post(f"{BASE}/api/v3/ram-drop", json={"text": "top-secret-ram-token-99", "burn_after_read": True}).json()
    r1 = s.get(f"{BASE}/api/v3/ram-drop/{ram['token']}").json()
    check("RAM drop read OK & burned", r1["text"] == "top-secret-ram-token-99" and r1["burned"] is True)
    r2 = s.get(f"{BASE}/api/v3/ram-drop/{ram['token']}")
    check("RAM drop gone after burn (404)", r2.status_code == 404)

    # 5. Remote Archive Explorer + Zip-Slip protection
    zip_path = ROOT / "securedrop" / "storage" / "pulls" / "direct_drops" / "v3_test_archive.zip"
    with zipfile.ZipFile(zip_path, "w") as zf:
        zf.writestr("docs/hello.txt", "hello from inside zip!")
    alist = s.get(f"{BASE}/api/v3/archive/list", params={"filename": zip_path.name}).json()
    check("Archive list OK", alist["entry_count"] == 1 and alist["entries"][0]["name"] == "docs/hello.txt")
    ext = s.get(f"{BASE}/api/v3/archive/extract", params={"filename": zip_path.name, "member": "docs/hello.txt"})
    check("Archive single-file extract OK", ext.status_code == 200 and ext.text == "hello from inside zip!")
    bad = s.get(f"{BASE}/api/v3/archive/extract", params={"filename": zip_path.name, "member": "../../etc/passwd"})
    check("Archive Zip-Slip blocked (400)", bad.status_code == 400)
    zip_path.unlink(missing_ok=True)

    # 6. Ed25519 Identity & TOFU Pinning
    ident = s.get(f"{BASE}/api/v3/identity", params={"nonce": "verify-me"}).json()
    check("Identity signature valid", NodeIdentity.verify_signature(ident["public_key_b64"], b"verify-me", ident["signature_b64"]))

    # 7. PAKE Wormhole Rendezvous
    wh = s.post(f"{BASE}/api/v3/wormhole/create", json={"sender_pubkey": "pubA", "metadata": {"note": "test"}}).json()
    cl = s.post(f"{BASE}/api/v3/wormhole/claim", json={"code": wh["code"], "receiver_pubkey": "pubB"}).json()
    check("Wormhole rendezvous claim OK", cl["sender_pubkey"] == "pubA")

    # 8. Clipboard Image Sync
    png_b64 = base64.b64encode(b"\x89PNG\r\n\x1a\nFAKEPNG").decode()
    cimg = s.post(f"{BASE}/api/v3/clipboard/image", json={"filename": "shot.png", "mime": "image/png", "data_b64": png_b64}).json()
    fetched = s.get(f"{BASE}{cimg['url']}")
    check("Clipboard image sync OK", fetched.status_code == 200 and fetched.headers["content-type"] == "image/png")

    # 9. CLI `./sd status` & stdin pipe
    cli_out = subprocess.check_output([str(ROOT / "sd"), "status"], timeout=10).decode()
    check("CLI ./sd status OK", "SecureDrop LAN v3.0.0" in cli_out, cli_out.splitlines()[0])


if __name__ == "__main__":
    test_crypto_unit()
    test_live_api()
    print("\nALL SECUREDROP v3.0 APEX VERIFICATION CHECKS PASSED!")
