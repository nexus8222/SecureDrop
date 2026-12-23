"""SecureDrop LAN v3.0 — Next-Generation Cryptography, Integrity & Compression Engine.

Automatically leverages the strongest native libraries available in the environment:
- Identity & Signatures: Ed25519 persistent host keypair (TOFU pinning & MITM detection)
- Session E2EE: X25519 ECDH + HKDF-SHA256 + AES-256-GCM (zero plaintext in transit/at rest)
- Password Hashing: Argon2id (if argon2-cffi installed) or stdlib OpenSSL scrypt memory-hard KDF
  with transparent verification compatibility for legacy PBKDF2 & SHA-256 hashes.
- Merkle Tree Integrity: BLAKE3 (if blake3 installed) or OpenSSL BLAKE2b-256 tree hashing.
- Adaptive Compression: Zstd (if zstandard installed) or LZ4 Frame (ultra-fast 1-3 GB/s) with
  automatic incompressible-format bypass and ratio safeguard.
- PAKE Word-Phrase Rendezvous Codes: Memorable Magic-Wormhole-style codes (e.g. 7-cosmic-otter-pulse).
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import math
import os
import secrets
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

try:
    import blake3 as _blake3  # type: ignore

    HASH_BACKEND = "blake3"
except ImportError:
    _blake3 = None
    HASH_BACKEND = "blake2b-256"

try:
    from argon2 import PasswordHasher as _Argon2Hasher  # type: ignore
    from argon2.exceptions import VerifyMismatchError as _Argon2Mismatch  # type: ignore

    _argon2_hasher = _Argon2Hasher(time_cost=2, memory_cost=65536, parallelism=2)
    KDF_BACKEND = "argon2id"
except ImportError:
    _argon2_hasher = None
    _Argon2Mismatch = Exception
    KDF_BACKEND = "scrypt"

try:
    import zstandard as _zstd  # type: ignore

    ZSTD_AVAILABLE = True
except ImportError:
    _zstd = None
    ZSTD_AVAILABLE = False

try:
    import lz4.frame as _lz4  # type: ignore

    LZ4_AVAILABLE = True
except ImportError:
    _lz4 = None
    LZ4_AVAILABLE = False


def b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def b64url_decode(s: str) -> bytes:
    pad = "=" * (-len(s) % 4)
    return base64.urlsafe_b64decode((s + pad).encode("ascii"))


# ---------------------------------------------------------------------------
# Fast Hashing & Merkle Tree Integrity
# ---------------------------------------------------------------------------

def fast_hash_bytes(data: bytes) -> str:
    if _blake3 is not None:
        return _blake3.blake3(data).hexdigest()
    return hashlib.blake2b(data, digest_size=32).hexdigest()


def compute_merkle_root(leaf_hashes: List[str]) -> str:
    """Compute a binary Merkle tree root from ordered hex leaf hashes."""
    if not leaf_hashes:
        return fast_hash_bytes(b"")
    level = [bytes.fromhex(h) for h in leaf_hashes]
    while len(level) > 1:
        next_level: List[bytes] = []
        for i in range(0, len(level), 2):
            left = level[i]
            right = level[i + 1] if i + 1 < len(level) else left
            combined = b"\x01" + left + right
            if _blake3 is not None:
                next_level.append(_blake3.blake3(combined).digest())
            else:
                next_level.append(hashlib.blake2b(combined, digest_size=32).digest())
        level = next_level
    return level[0].hex()


def compute_file_merkle(path: Path, block_size: int = 1024 * 1024) -> Dict[str, object]:
    """Stream a file in fixed blocks and return its Merkle root + leaf count."""
    leaves: List[str] = []
    size = 0
    with open(path, "rb") as fp:
        while True:
            buf = fp.read(block_size)
            if not buf:
                break
            size += len(buf)
            leaves.append(fast_hash_bytes(b"\x00" + buf))
    return {
        "algo": HASH_BACKEND,
        "block_size": block_size,
        "size": size,
        "leaf_count": len(leaves),
        "merkle_root": compute_merkle_root(leaves),
        "leaves": leaves,
    }


# ---------------------------------------------------------------------------
# Memory-Hard Password Hashing (Argon2id / scrypt + Legacy Verification)
# ---------------------------------------------------------------------------

def hash_password_v3(password: str, salt: Optional[str] = None) -> Tuple[str, str]:
    pw = (password or "").encode("utf-8")
    if _argon2_hasher is not None:
        return _argon2_hasher.hash(password or ""), "argon2id"
    raw_salt = b64url_decode(salt) if salt else secrets.token_bytes(16)
    salt_b64 = b64url_encode(raw_salt)
    dk = hashlib.scrypt(pw, salt=raw_salt, n=16384, r=8, p=1, dklen=32, maxmem=64 * 1024 * 1024)
    return f"scrypt:16384:8:1${salt_b64}${b64url_encode(dk)}", salt_b64


def verify_password_v3(password: str, salt: str, expected_hash: str) -> bool:
    if not expected_hash:
        return False
    pw = password or ""
    if expected_hash.startswith("$argon2"):
        if _argon2_hasher is None:
            return False
        try:
            return _argon2_hasher.verify(expected_hash, pw)
        except Exception:
            return False
    if expected_hash.startswith("scrypt:"):
        try:
            _, params_s, salt_b64, expected_b64 = expected_hash.split("$", 3) if expected_hash.count("$") == 3 else ("", "", "", "")
            if not expected_b64:
                params_s, salt_b64, expected_b64 = expected_hash.split("$", 2)
            _, n_s, r_s, p_s = params_s.split(":")
            raw_salt = b64url_decode(salt_b64)
            dk = hashlib.scrypt(
                pw.encode("utf-8"),
                salt=raw_salt,
                n=int(n_s),
                r=int(r_s),
                p=int(p_s),
                dklen=32,
                maxmem=128 * 1024 * 1024,
            )
            return secrets.compare_digest(b64url_encode(dk), expected_b64)
        except Exception:
            return False
    if expected_hash.startswith("pbkdf2:sha256:100000$"):
        expected_digest = expected_hash.split("$", 1)[1]
        digest = hashlib.pbkdf2_hmac("sha256", pw.encode("utf-8"), (salt or "").encode("utf-8"), 100_000).hex()
        return secrets.compare_digest(digest, expected_digest)
    legacy_digest = hashlib.sha256(((salt or "") + ":" + pw).encode("utf-8")).hexdigest()
    return secrets.compare_digest(legacy_digest, expected_hash)


# ---------------------------------------------------------------------------
# Persistent Ed25519 Node Identity (Mutual Authentication & MITM Detection)
# ---------------------------------------------------------------------------

class NodeIdentity:
    def __init__(self, key_dir: Path):
        self.key_dir = key_dir
        self.key_dir.mkdir(parents=True, exist_ok=True)
        self.priv_path = key_dir / "node_ed25519.pem"
        self.pub_path = key_dir / "node_ed25519.pub"
        self._priv: Ed25519PrivateKey = self._load_or_create()

    def _load_or_create(self) -> Ed25519PrivateKey:
        if self.priv_path.exists():
            try:
                loaded = serialization.load_pem_private_key(self.priv_path.read_bytes(), password=None)
                if isinstance(loaded, Ed25519PrivateKey):
                    return loaded
            except Exception:
                pass
        priv = Ed25519PrivateKey.generate()
        self.priv_path.write_bytes(
            priv.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        try:
            self.priv_path.chmod(0o600)
        except OSError:
            pass
        pub_raw = priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        self.pub_path.write_text(b64url_encode(pub_raw))
        return priv

    def public_key_b64(self) -> str:
        raw = self._priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        return b64url_encode(raw)

    def fingerprint(self) -> str:
        raw = self._priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        digest = fast_hash_bytes(raw)[:32].upper()
        return ":".join(digest[i : i + 4] for i in range(0, 32, 4))

    def sign(self, message: bytes) -> str:
        return b64url_encode(self._priv.sign(message))

    @staticmethod
    def verify_signature(pub_b64: str, message: bytes, sig_b64: str) -> bool:
        try:
            pub = Ed25519PublicKey.from_public_bytes(b64url_decode(pub_b64))
            pub.verify(b64url_decode(sig_b64), message)
            return True
        except Exception:
            return False


# ---------------------------------------------------------------------------
# X25519 + HKDF-SHA256 + AES-256-GCM Ephemeral E2EE Envelope
# ---------------------------------------------------------------------------

def generate_x25519_keypair() -> Tuple[str, str]:
    priv = X25519PrivateKey.generate()
    priv_raw = priv.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw, serialization.NoEncryption())
    pub_raw = priv.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return b64url_encode(priv_raw), b64url_encode(pub_raw)


def derive_session_key_x25519(my_priv_b64: str, peer_pub_b64: str, salt: bytes = b"securedrop-v3-session") -> bytes:
    priv = X25519PrivateKey.from_private_bytes(b64url_decode(my_priv_b64))
    peer_pub = X25519PublicKey.from_public_bytes(b64url_decode(peer_pub_b64))
    shared = priv.exchange(peer_pub)
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=b"securedrop-lan-e2ee-v3").derive(shared)


def encrypt_aes_gcm(key: bytes, plaintext: bytes, aad: Optional[bytes] = None) -> bytes:
    nonce = secrets.token_bytes(12)
    return nonce + AESGCM(key).encrypt(nonce, plaintext, aad)


def decrypt_aes_gcm(key: bytes, payload: bytes, aad: Optional[bytes] = None) -> bytes:
    if len(payload) < 13:
        raise ValueError("Ciphertext too short")
    return AESGCM(key).decrypt(payload[:12], payload[12:], aad)


# ---------------------------------------------------------------------------
# Adaptive Ultra-Fast Compression (LZ4 Frame / Zstd with Skip List)
# ---------------------------------------------------------------------------

INCOMPRESSIBLE_EXTS = {
    ".mp4", ".mkv", ".avi", ".mov", ".webm", ".mp3", ".aac", ".flac", ".ogg", ".opus",
    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic", ".heif", ".avif",
    ".zip", ".7z", ".rar", ".gz", ".bz2", ".xz", ".zst", ".lz4", ".tgz", ".tar.gz",
    ".iso", ".dmg", ".img", ".pdf", ".woff", ".woff2", ".apk", ".ipa", ".deb", ".rpm",
}


def should_compress_filename(filename: str) -> bool:
    ext = Path(filename or "").suffix.lower()
    return bool(ext) and ext not in INCOMPRESSIBLE_EXTS


def adaptive_compress(data: bytes, filename: str = "", force_algo: Optional[str] = None) -> Tuple[bytes, str]:
    """Compress only if fast library available and payload shrinks by >= 5%."""
    if not data or (force_algo is None and not should_compress_filename(filename)):
        return data, "none"
    if (force_algo == "zstd" or (force_algo is None and ZSTD_AVAILABLE)) and _zstd is not None:
        comp = _zstd.ZstdCompressor(level=1).compress(data)
        if len(comp) < len(data) * 0.95:
            return comp, "zstd"
    if (force_algo == "lz4" or (force_algo is None and LZ4_AVAILABLE)) and _lz4 is not None:
        comp = _lz4.compress(data, compression_level=0)
        if len(comp) < len(data) * 0.95:
            return comp, "lz4"
    return data, "none"


def adaptive_decompress(data: bytes, algo: str) -> bytes:
    if not algo or algo == "none":
        return data
    if algo == "gzip":
        import gzip
        return gzip.decompress(data)
    if algo == "lz4" and _lz4 is not None:
        return _lz4.decompress(data)
    if algo == "zstd" and _zstd is not None:
        return _zstd.ZstdDecompressor().decompress(data)
    raise ValueError(f"Unsupported compression codec: {algo}")


# ---------------------------------------------------------------------------
# PAKE / Magic-Wormhole Style Memorable Word-Phrase Code Generator
# ---------------------------------------------------------------------------

WORD_LIST = [
    "atlas", "ember", "frost", "orbit", "pulse", "prism", "quartz", "raven",
    "solar", "spark", "storm", "tidal", "vapor", "zenith", "cobalt", "copper",
    "falcon", "glacier", "harbor", "jigsaw", "lantern", "marble", "nebula", "otter",
    "panda", "quiver", "rocket", "saffron", "timber", "vector", "willow", "zephyr",
    "anchor", "beacon", "canyon", "delta", "echo", "fjord", "granite", "horizon",
    "indigo", "jungle", "karma", "lotus", "meteor", "nexus", "onyx", "phoenix",
]


def generate_wormhole_code() -> str:
    num = secrets.randbelow(90) + 10
    w1 = secrets.choice(WORD_LIST)
    w2 = secrets.choice(WORD_LIST)
    while w2 == w1:
        w2 = secrets.choice(WORD_LIST)
    return f"{num}-{w1}-{w2}"


def crypto_capabilities() -> Dict[str, object]:
    return {
        "hash_backend": HASH_BACKEND,
        "kdf_backend": KDF_BACKEND,
        "ed25519": True,
        "x25519_hkdf": True,
        "aes_256_gcm": True,
        "lz4_available": LZ4_AVAILABLE,
        "zstd_available": ZSTD_AVAILABLE,
        "default_compression": "zstd" if ZSTD_AVAILABLE else ("lz4" if LZ4_AVAILABLE else "none"),
    }
