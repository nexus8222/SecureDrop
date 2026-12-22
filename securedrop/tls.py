"""Self-contained Local LAN TLS / Root CA certificate generator for SecureDrop LAN.

Generates a persistent local Root CA and a leaf server certificate with Subject
Alternative Names (SANs) covering localhost, 127.0.0.1, the host's DNS name, and
all detected local LAN IPv4 addresses. Enables HTTPS/WSS on LAN IPs so modern
browsers unlock WebCrypto (AES-GCM 256 E2EE) and Clipboard API everywhere.
"""
from __future__ import annotations

import datetime
import ipaddress
import socket
from pathlib import Path
from typing import Iterable, Tuple

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


def _utc_now() -> datetime.datetime:
    return datetime.datetime.now(datetime.timezone.utc)


def ensure_lan_tls_certs(cert_dir: Path, lan_ips: Iterable[str]) -> Tuple[Path, Path, Path]:
    """Ensure a local Root CA and LAN leaf certificate exist and include current LAN IPs.

    Returns (ca_cert_path, server_cert_path, server_key_path).
    """
    cert_dir.mkdir(parents=True, exist_ok=True)
    ca_key_path = cert_dir / "securedrop-ca.key"
    ca_cert_path = cert_dir / "securedrop-ca.crt"
    srv_key_path = cert_dir / "securedrop-server.key"
    srv_cert_path = cert_dir / "securedrop-server.crt"

    # 1. Load or generate persistent local Root CA
    if ca_key_path.exists() and ca_cert_path.exists():
        ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
        ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
    else:
        ca_key = ec.generate_private_key(ec.SECP256R1())
        ca_subject = x509.Name(
            [
                x509.NameAttribute(NameOID.ORGANIZATION_NAME, "SecureDrop LAN"),
                x509.NameAttribute(NameOID.COMMON_NAME, "SecureDrop LAN Local Root CA"),
            ]
        )
        now_dt = _utc_now()
        ca_cert = (
            x509.CertificateBuilder()
            .subject_name(ca_subject)
            .issuer_name(ca_subject)
            .public_key(ca_key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now_dt - datetime.timedelta(minutes=5))
            .not_valid_after(now_dt + datetime.timedelta(days=3650))
            .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    content_commitment=False,
                    key_encipherment=False,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=True,
                    crl_sign=True,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
            .add_extension(
                x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()),
                critical=False,
            )
            .sign(ca_key, hashes.SHA256())
        )
        ca_key_path.write_bytes(
            ca_key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        ca_key_path.chmod(0o600)
        ca_cert_path.write_bytes(ca_cert.public_bytes(serialization.Encoding.PEM))

    # 2. Gather desired SANs
    desired_ips = {"127.0.0.1"}
    for ip_str in lan_ips:
        try:
            ip_obj = ipaddress.ip_address(ip_str.strip())
            desired_ips.add(str(ip_obj))
        except ValueError:
            continue

    hostname = socket.gethostname()
    desired_dns = {"localhost", hostname, f"{hostname}.local"}

    # Check if existing server cert already covers all IPs & is still valid
    need_regen = True
    if srv_key_path.exists() and srv_cert_path.exists():
        try:
            existing_cert = x509.load_pem_x509_certificate(srv_cert_path.read_bytes())
            san = existing_cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
            existing_ips = {str(ip) for ip in san.get_values_for_type(x509.IPAddress)}
            exp = existing_cert.not_valid_after_utc
            if desired_ips.issubset(existing_ips) and exp > _utc_now() + datetime.timedelta(days=14):
                need_regen = False
        except Exception:
            need_regen = True

    if need_regen:
        srv_key = ec.generate_private_key(ec.SECP256R1())
        srv_subject = x509.Name(
            [
                x509.NameAttribute(NameOID.ORGANIZATION_NAME, "SecureDrop LAN"),
                x509.NameAttribute(NameOID.COMMON_NAME, hostname or "securedrop.local"),
            ]
        )
        san_entries = [x509.DNSName(d) for d in sorted(desired_dns) if d] + [
            x509.IPAddress(ipaddress.ip_address(ip)) for ip in sorted(desired_ips)
        ]
        now_dt = _utc_now()
        srv_cert = (
            x509.CertificateBuilder()
            .subject_name(srv_subject)
            .issuer_name(ca_cert.subject)
            .public_key(srv_key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now_dt - datetime.timedelta(minutes=5))
            .not_valid_after(now_dt + datetime.timedelta(days=395))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    content_commitment=False,
                    key_encipherment=True,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=False,
                    crl_sign=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
            .add_extension(
                x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
                critical=False,
            )
            .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
            .sign(ca_key, hashes.SHA256())
        )
        srv_key_path.write_bytes(
            srv_key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        srv_key_path.chmod(0o600)
        srv_cert_path.write_bytes(srv_cert.public_bytes(serialization.Encoding.PEM))

    return ca_cert_path, srv_cert_path, srv_key_path
