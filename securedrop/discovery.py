"""Multi-protocol Nearby LAN Host Discovery Engine for SecureDrop LAN.

Combines four complementary discovery layers so nearby SecureDrop hosts are
discovered reliably across Wi-Fi, Ethernet, macOS/iOS, Android, Windows, Linux,
and networks with IGMP snooping or broadcast filtering:

1. Per-interface UDP Multicast (239.255.45.67:45678) with explicit IP_MULTICAST_IF.
2. Exact-CIDR subnet-directed UDP broadcasts across all active physical NICs.
3. Zero-dependency pure-Python mDNS / DNS-SD (224.0.0.251:5353) for
   `_securedrop._tcp.local.` PTR/SRV/TXT/A announcements & queries.
4. Fast parallel on-demand LAN subnet HTTP scanner (`/api/health` + bidirectional
   `/api/discovery/announce`) with strict private-subnet-only SSRF protection.
"""
from __future__ import annotations

import concurrent.futures
import ipaddress
import json
import os
import re
import socket
import struct
import subprocess
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple

import requests

MULTICAST_GROUP = "239.255.45.67"
MDNS_GROUP = "224.0.0.251"
MDNS_PORT = 5353
MDNS_SERVICE = "_securedrop._tcp.local"

VIRTUAL_IFACE_PREFIXES = (
    "docker",
    "br-",
    "veth",
    "virbr",
    "lxc",
    "lxd",
    "cni",
    "flannel",
    "kube",
    "podman",
    "tun",
    "tap",
    "wg",
    "tailscale",
    "zt",
)


@dataclass
class NetworkInterface:
    name: str
    ip: str
    prefixlen: int
    broadcast: str
    network: str
    is_virtual: bool


def get_network_interfaces() -> List[NetworkInterface]:
    """Discover all non-loopback IPv4 interfaces with their exact CIDR masks."""
    interfaces: List[NetworkInterface] = []
    seen_ips = set()

    # 1. Linux `ip -4 -o addr show` gives exact interface names and CIDR prefixes
    try:
        out = subprocess.check_output(["ip", "-4", "-o", "addr", "show"], stderr=subprocess.DEVNULL, timeout=2).decode()
        for line in out.splitlines():
            parts = line.split()
            if len(parts) < 4:
                continue
            iface_name = parts[1]
            cidr = None
            for idx, tok in enumerate(parts):
                if tok == "inet" and idx + 1 < len(parts):
                    cidr = parts[idx + 1]
                    break
            if not cidr or "/" not in cidr:
                continue
            try:
                iface = ipaddress.IPv4Interface(cidr)
            except ValueError:
                continue
            if iface.ip.is_loopback or iface.ip.is_link_local:
                continue
            ip_str = str(iface.ip)
            if ip_str in seen_ips:
                continue
            seen_ips.add(ip_str)
            is_virt = iface_name.lower().startswith(VIRTUAL_IFACE_PREFIXES)
            interfaces.append(
                NetworkInterface(
                    name=iface_name,
                    ip=ip_str,
                    prefixlen=iface.network.prefixlen,
                    broadcast=str(iface.network.broadcast_address),
                    network=str(iface.network),
                    is_virtual=is_virt,
                )
            )
    except Exception:
        pass

    # 2. Cross-platform fallback (macOS / Windows / Termux / minimal containers)
    if not interfaces:
        fallback_ips = set()
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("10.255.255.255", 1))
            fallback_ips.add(s.getsockname()[0])
            s.close()
        except Exception:
            pass
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("8.8.8.8", 80))
            fallback_ips.add(s.getsockname()[0])
            s.close()
        except Exception:
            pass
        try:
            for item in socket.getaddrinfo(socket.gethostname(), None, family=socket.AF_INET):
                fallback_ips.add(item[4][0])
        except Exception:
            pass

        for ip_str in sorted(fallback_ips):
            try:
                ip_obj = ipaddress.IPv4Address(ip_str)
            except ValueError:
                continue
            if ip_obj.is_loopback or ip_obj.is_link_local or ip_str in seen_ips:
                continue
            seen_ips.add(ip_str)
            net = ipaddress.IPv4Network(f"{ip_str}/24", strict=False)
            interfaces.append(
                NetworkInterface(
                    name="lan",
                    ip=ip_str,
                    prefixlen=24,
                    broadcast=str(net.broadcast_address),
                    network=str(net),
                    is_virtual=False,
                )
            )

    # Sort physical interfaces before virtual ones
    interfaces.sort(key=lambda x: (x.is_virtual, x.ip))
    return interfaces


def get_primary_lan_ips(include_virtual: bool = False) -> List[str]:
    ifaces = get_network_interfaces()
    physical = [i.ip for i in ifaces if not i.is_virtual]
    if physical and not include_virtual:
        return physical
    all_ips = [i.ip for i in ifaces]
    return all_ips or ["127.0.0.1"]


def get_subnet_broadcasts() -> List[str]:
    out = {"255.255.255.255"}
    for iface in get_network_interfaces():
        if not iface.is_virtual:
            out.add(iface.broadcast)
    return sorted(out)


# ---------------------------------------------------------------------------
# Lightweight Pure-Python mDNS (DNS-SD) Encoder / Decoder for _securedrop._tcp
# ---------------------------------------------------------------------------

def _encode_dns_name(name: str) -> bytes:
    out = bytearray()
    for label in name.strip(".").split("."):
        encoded = label.encode("utf-8")[:63]
        out.append(len(encoded))
        out.extend(encoded)
    out.append(0)
    return bytes(out)


def _decode_dns_name(packet: bytes, offset: int) -> Tuple[str, int]:
    labels: List[str] = []
    jumped = False
    orig_offset = offset
    seen = set()
    while offset < len(packet):
        if offset in seen:
            break
        seen.add(offset)
        length = packet[offset]
        if length == 0:
            offset += 1
            break
        if (length & 0xC0) == 0xC0:
            if offset + 1 >= len(packet):
                break
            ptr = ((length & 0x3F) << 8) | packet[offset + 1]
            if not jumped:
                orig_offset = offset + 2
                jumped = True
            offset = ptr
            continue
        offset += 1
        labels.append(packet[offset : offset + length].decode("utf-8", errors="ignore"))
        offset += length
    return ".".join(labels), (orig_offset if jumped else offset)


def build_mdns_query() -> bytes:
    """Build a standard mDNS PTR query for `_securedrop._tcp.local`."""
    header = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0)
    qname = _encode_dns_name(MDNS_SERVICE)
    question = qname + struct.pack(">HH", 12, 1)  # PTR, IN
    return header + question


def build_mdns_announcement(
    instance_id: str,
    device_name: str,
    web_port: int,
    tcp_port: int,
    ips: List[str],
    version: str,
    visibility: str,
    fingerprint: str,
) -> bytes:
    """Build a zero-dependency mDNS response advertising PTR + TXT + SRV + A records."""
    safe_inst = re.sub(r"[^a-zA-Z0-9_-]", "", instance_id)[:40] or "node"
    instance_fqdn = f"{safe_inst}.{MDNS_SERVICE}"
    host_fqdn = f"{safe_inst}.local"

    records: List[bytes] = []

    # 1. PTR: _securedrop._tcp.local -> <inst>._securedrop._tcp.local
    ptr_rdata = _encode_dns_name(instance_fqdn)
    records.append(_encode_dns_name(MDNS_SERVICE) + struct.pack(">HHIH", 12, 1, 120, len(ptr_rdata)) + ptr_rdata)

    # 2. SRV: <inst>._securedrop._tcp.local -> port, target
    srv_rdata = struct.pack(">HHH", 0, 0, web_port) + _encode_dns_name(host_fqdn)
    records.append(_encode_dns_name(instance_fqdn) + struct.pack(">HHIH", 33, 0x8001, 120, len(srv_rdata)) + srv_rdata)

    # 3. TXT: key=value metadata
    txt_pairs = [
        f"id={instance_id}",
        f"name={device_name[:48]}",
        f"wp={web_port}",
        f"tp={tcp_port}",
        f"v={version}",
        f"vis={visibility}",
        f"fp={fingerprint[:32]}",
    ]
    txt_rdata = bytearray()
    for kv in txt_pairs:
        b = kv.encode("utf-8")[:250]
        txt_rdata.append(len(b))
        txt_rdata.extend(b)
    records.append(
        _encode_dns_name(instance_fqdn) + struct.pack(">HHIH", 16, 0x8001, 120, len(txt_rdata)) + bytes(txt_rdata)
    )

    # 4. A records for primary LAN IPs
    for ip in ips[:4]:
        try:
            ip_bytes = socket.inet_aton(ip)
            records.append(_encode_dns_name(host_fqdn) + struct.pack(">HHIH", 1, 0x8001, 120, 4) + ip_bytes)
        except OSError:
            continue

    header = struct.pack(">HHHHHH", 0, 0x8400, 0, len(records), 0, 0)
    return header + b"".join(records)


def parse_mdns_packet(packet: bytes) -> Tuple[bool, Optional[Dict[str, Any]]]:
    """Parse an incoming mDNS packet.

    Returns (is_query_for_us, peer_msg_dict_or_None).
    """
    if len(packet) < 12:
        return False, None
    _tid, flags, qdcount, ancount, nscount, arcount = struct.unpack(">HHHHHH", packet[:12])
    offset = 12
    is_query = False

    for _ in range(qdcount):
        qname, offset = _decode_dns_name(packet, offset)
        if offset + 4 > len(packet):
            return is_query, None
        offset += 4
        if qname.lower().rstrip(".") == MDNS_SERVICE:
            is_query = True

    if not (flags & 0x8000):
        return is_query, None

    txt_kv: Dict[str, str] = {}
    ips: List[str] = []
    srv_port: Optional[int] = None
    matched_service = False

    total_rr = ancount + nscount + arcount
    for _ in range(total_rr):
        if offset >= len(packet):
            break
        rname, offset = _decode_dns_name(packet, offset)
        if offset + 10 > len(packet):
            break
        rtype, _rclass, _ttl, rdlen = struct.unpack(">HHIH", packet[offset : offset + 10])
        offset += 10
        if offset + rdlen > len(packet):
            break
        rdata = packet[offset : offset + rdlen]
        offset += rdlen

        rname_l = rname.lower().rstrip(".")
        if MDNS_SERVICE in rname_l:
            matched_service = True

        if rtype == 16 and matched_service:  # TXT
            idx = 0
            while idx < len(rdata):
                slen = rdata[idx]
                idx += 1
                chunk = rdata[idx : idx + slen].decode("utf-8", errors="ignore")
                idx += slen
                if "=" in chunk:
                    k, v = chunk.split("=", 1)
                    txt_kv[k] = v
        elif rtype == 33 and matched_service and len(rdata) >= 6:  # SRV
            _prio, _weight, srv_port = struct.unpack(">HHH", rdata[:6])
        elif rtype == 1 and len(rdata) == 4:  # A
            ips.append(socket.inet_ntoa(rdata))

    if matched_service and txt_kv.get("id"):
        return False, {
            "type": "securedrop_v2",
            "kind": "mdns",
            "device_id": txt_kv.get("id"),
            "name": txt_kv.get("name") or "SecureDrop Peer",
            "ips": ips,
            "web_port": int(txt_kv.get("wp") or srv_port or 8000),
            "tcp_port": int(txt_kv.get("tp") or 9001),
            "version": txt_kv.get("v") or "2.5.0",
            "visibility": txt_kv.get("vis") or "everyone",
            "fingerprint": txt_kv.get("fp") or "",
            "discovery_method": "mdns",
        }
    return is_query, None


class DiscoveryService:
    """Multi-protocol LAN peer discovery (UDP Multicast + Broadcast + mDNS + Active Subnet Scan)."""

    def __init__(
        self,
        web_port: int,
        tcp_port: int,
        discovery_port: int,
        app_name: str,
        app_version: str,
        default_device_name: str,
        get_setting: Callable[[str, Optional[str]], Optional[str]],
        store_peer_cb: Callable[[Dict[str, Any], str], None],
        use_tls: bool = False,
    ):
        self.web_port = web_port
        self.tcp_port = tcp_port
        self.discovery_port = discovery_port
        self.app_name = app_name
        self.app_version = app_version
        self.default_device_name = default_device_name
        self.get_setting = get_setting
        self.store_peer_cb = store_peer_cb
        self.use_tls = use_tls

        self.stop_event = threading.Event()
        self.threads: List[threading.Thread] = []
        self._scan_lock = threading.Lock()
        self._last_scan_ts = 0.0
        self._scanning = False

    def payload(self, kind: str = "hello") -> Dict[str, Any]:
        return {
            "type": "securedrop_v2",
            "kind": kind,
            "app": self.app_name,
            "version": self.app_version,
            "device_id": self.get_setting("device_id", ""),
            "name": self.get_setting("device_name", self.default_device_name),
            "ips": get_primary_lan_ips(include_virtual=False),
            "web_port": self.web_port,
            "tcp_port": self.tcp_port,
            "tls": self.use_tls,
            "fingerprint": self.get_setting("identity_fingerprint", ""),
            "visibility": self.get_setting("node_visibility", "everyone"),
            "ts": int(time.time()),
        }

    def start(self) -> None:
        self.threads = [
            threading.Thread(target=self._listen_udp, name="sd-udp-discovery", daemon=True),
            threading.Thread(target=self._listen_mdns, name="sd-mdns-discovery", daemon=True),
            threading.Thread(target=self._announce_loop, name="sd-announce-loop", daemon=True),
        ]
        for t in self.threads:
            t.start()

    def stop(self) -> None:
        self.stop_event.set()

    def probe(self) -> None:
        self._send_udp("probe")
        self._send_mdns_query()

    def _send_direct(self, target_ip: str, kind: str) -> None:
        msg = json.dumps(self.payload(kind)).encode()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.settimeout(0.4)
            sock.sendto(msg, (target_ip, self.discovery_port))
        except Exception:
            pass
        finally:
            sock.close()

    def _send_udp(self, kind: str) -> None:
        vis = self.get_setting("node_visibility", "everyone")
        if vis == "hidden" and kind != "probe":
            return
        msg = json.dumps(self.payload(kind)).encode()

        # 1. Multicast UDP explicitly sent on EVERY non-virtual IPv4 interface
        lan_ips = get_primary_lan_ips(include_virtual=False)
        for ip in lan_ips:
            msock = None
            try:
                msock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
                msock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
                msock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 0)
                msock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
                msock.settimeout(0.2)
                msock.sendto(msg, (MULTICAST_GROUP, self.discovery_port))
            except Exception:
                pass
            finally:
                if msock:
                    msock.close()

        # 2. Exact-CIDR Subnet Broadcast fallback
        targets = get_subnet_broadcasts()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.settimeout(0.2)
            for target in targets:
                try:
                    sock.sendto(msg, (target, self.discovery_port))
                except Exception:
                    pass
        finally:
            sock.close()

    def _send_mdns_announcement(self) -> None:
        vis = self.get_setting("node_visibility", "everyone")
        if vis == "hidden":
            return
        dev_id = self.get_setting("device_id", "") or "dev_local"
        dev_name = self.get_setting("device_name", self.default_device_name) or self.default_device_name
        fp = self.get_setting("identity_fingerprint", "") or ""
        ips = get_primary_lan_ips(include_virtual=False)
        pkt = build_mdns_announcement(
            instance_id=dev_id,
            device_name=dev_name,
            web_port=self.web_port,
            tcp_port=self.tcp_port,
            ips=ips,
            version=self.app_version,
            visibility=vis or "everyone",
            fingerprint=fp,
        )
        for ip in ips:
            sock = None
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
                sock.sendto(pkt, (MDNS_GROUP, MDNS_PORT))
            except Exception:
                pass
            finally:
                if sock:
                    sock.close()

    def _send_mdns_query(self) -> None:
        pkt = build_mdns_query()
        for ip in get_primary_lan_ips(include_virtual=False):
            sock = None
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
                sock.sendto(pkt, (MDNS_GROUP, MDNS_PORT))
            except Exception:
                pass
            finally:
                if sock:
                    sock.close()

    def _announce_loop(self) -> None:
        # Send immediate discovery burst on startup
        self._send_udp("probe")
        self._send_mdns_announcement()
        self._send_mdns_query()
        tick = 0
        while not self.stop_event.is_set():
            self.stop_event.wait(5)
            if self.stop_event.is_set():
                break
            self._send_udp("hello")
            if tick % 2 == 0:
                self._send_mdns_announcement()
            if tick % 4 == 0:
                self._send_mdns_query()
            tick += 1

    def _listen_udp(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if hasattr(socket, "SO_REUSEPORT"):
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
                except OSError:
                    pass
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.bind(("", self.discovery_port))
            sock.settimeout(1.0)

            try:
                mreq = struct.pack("4sl", socket.inet_aton(MULTICAST_GROUP), socket.INADDR_ANY)
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
            except Exception:
                pass
            for ip in get_primary_lan_ips(include_virtual=True):
                try:
                    mreq = socket.inet_aton(MULTICAST_GROUP) + socket.inet_aton(ip)
                    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
                except Exception:
                    pass

            while not self.stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(65535)
                except socket.timeout:
                    continue
                except Exception:
                    continue
                try:
                    msg = json.loads(data.decode("utf-8", errors="ignore"))
                except Exception:
                    continue
                if msg.get("type") != "securedrop_v2":
                    continue
                if msg.get("device_id") == self.get_setting("device_id", ""):
                    continue
                if msg.get("kind") == "probe":
                    self._send_direct(addr[0], "hello")
                msg.setdefault("discovery_method", "udp_multicast")
                self.store_peer_cb(msg, addr[0])
        finally:
            sock.close()

    def _listen_mdns(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if hasattr(socket, "SO_REUSEPORT"):
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
                except OSError:
                    pass
            try:
                sock.bind(("", MDNS_PORT))
            except OSError:
                # Port 5353 may be exclusively bound on some systems; mDNS transmit still works
                return
            sock.settimeout(1.0)
            for ip in get_primary_lan_ips(include_virtual=False):
                try:
                    mreq = socket.inet_aton(MDNS_GROUP) + socket.inet_aton(ip)
                    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
                except Exception:
                    pass

            while not self.stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(65535)
                except socket.timeout:
                    continue
                except Exception:
                    continue
                try:
                    is_query, peer_msg = parse_mdns_packet(data)
                except Exception:
                    continue
                if is_query:
                    self._send_mdns_announcement()
                if peer_msg and peer_msg.get("device_id") != self.get_setting("device_id", ""):
                    self.store_peer_cb(peer_msg, addr[0])
        finally:
            sock.close()

    def scan_subnet(self, ports: Optional[List[int]] = None) -> Dict[str, Any]:
        """Active parallel LAN /24 subnet scanner for networks that block multicast/broadcast.

        Strictly scans only RFC1918 private local subnets attached to physical interfaces.
        """
        with self._scan_lock:
            now_ts = time.time()
            if self._scanning:
                return {"ok": True, "status": "already_scanning", "discovered": 0, "scanned_hosts": 0}
            if now_ts - self._last_scan_ts < 5.0:
                return {"ok": True, "status": "cooldown", "discovered": 0, "scanned_hosts": 0}
            self._scanning = True
            self._last_scan_ts = now_ts

        try:
            target_ports = sorted(set(ports or [self.web_port, 8000]))
            ifaces = [i for i in get_network_interfaces() if not i.is_virtual]
            my_ips = {i.ip for i in ifaces}
            my_dev_id = self.get_setting("device_id", "")

            candidate_ips: List[str] = []
            for iface in ifaces:
                net = ipaddress.IPv4Network(iface.network, strict=False)
                if not net.is_private:
                    continue
                # Clamp large subnets (/16 etc.) to the local /24 around our own IP
                if net.prefixlen < 24:
                    net = ipaddress.IPv4Network(f"{iface.ip}/24", strict=False)
                for host in net.hosts():
                    h_str = str(host)
                    if h_str not in my_ips:
                        candidate_ips.append(h_str)

            candidate_ips = candidate_ips[:254]
            announce_body = self.payload("scan_announce")
            discovered = 0

            def probe_host(ip_str: str) -> Optional[Tuple[Dict[str, Any], str]]:
                for port in target_ports:
                    # Fast TCP SYN check first (~250ms timeout) so dead hosts fail immediately
                    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                    s.settimeout(0.25)
                    try:
                        if s.connect_ex((ip_str, port)) != 0:
                            continue
                    except Exception:
                        continue
                    finally:
                        s.close()

                    # Port is open! Try HTTP (and HTTPS if TLS) /api/discovery/announce
                    for scheme in (("https", "http") if self.use_tls else ("http", "https")):
                        try:
                            resp = requests.post(
                                f"{scheme}://{ip_str}:{port}/api/discovery/announce",
                                json=announce_body,
                                timeout=0.9,
                                verify=False,
                            )
                            if resp.status_code == 200:
                                data = resp.json()
                                peer_info = data.get("node") or data
                                if peer_info.get("type") == "securedrop_v2" and peer_info.get("device_id") != my_dev_id:
                                    peer_info["discovery_method"] = "active_scan"
                                    return peer_info, ip_str
                        except Exception:
                            continue
                return None

            with concurrent.futures.ThreadPoolExecutor(max_workers=64) as pool:
                for res in pool.map(probe_host, candidate_ips):
                    if res:
                        peer_info, sender_ip = res
                        self.store_peer_cb(peer_info, sender_ip)
                        discovered += 1

            return {
                "ok": True,
                "status": "completed",
                "scanned_hosts": len(candidate_ips),
                "discovered": discovered,
                "ports": target_ports,
            }
        finally:
            with self._scan_lock:
                self._scanning = False
