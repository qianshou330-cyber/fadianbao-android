#!/usr/bin/env python3
"""
Generate build-time FaDianBao (发电报) server & RSA-2048 configuration for Android.
Reads values from environment variables (injected via GitHub Secrets in CI).
When env vars are absent, emits safe localhost placeholder defaults so NO production
IP addresses or secrets are ever committed to Git.
"""
import base64
import hashlib
import os
import re
import struct
import sys
from pathlib import Path
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parent.parent

PLACEHOLDER_RSA_PEM = (
    "-----BEGIN RSA PUBLIC KEY-----\n"
    "MIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g\n"
    "5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO\n"
    "62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/\n"
    "+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9\n"
    "t6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs\n"
    "5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB\n"
    "-----END RSA PUBLIC KEY-----"
)


def _read_tlv(buf: bytes, pos: int):
    tag = buf[pos]
    pos += 1
    length = buf[pos]
    pos += 1
    if length & 0x80:
        nbytes = length & 0x7F
        length = int.from_bytes(buf[pos : pos + nbytes], "big")
        pos += nbytes
    return tag, buf[pos : pos + length], pos + length


def _tl_bytes(b: bytes) -> bytes:
    if len(b) < 254:
        out = bytes([len(b)]) + b
    else:
        out = bytes([254, len(b) & 0xFF, (len(b) >> 8) & 0xFF, (len(b) >> 16) & 0xFF]) + b
    pad = (4 - (len(out) % 4)) % 4
    return out + (b"\x00" * pad)


def normalize_to_pkcs1_and_fingerprint(pem_text: str):
    """
    Accept either PKCS#1 (-----BEGIN RSA PUBLIC KEY-----) or SPKI / X.509
    (-----BEGIN PUBLIC KEY-----) RSA public key PEM.
    Returns (pkcs1_pem_str, mtproto_64bit_fingerprint).
    BoringSSL's PEM_read_bio_RSAPublicKey in tgnet/Handshake.cpp requires PKCS#1.
    """
    b64 = "".join(
        line.strip()
        for line in pem_text.strip().splitlines()
        if line.strip() and not line.strip().startswith("-----")
    )
    der = base64.b64decode(b64)
    tag, seq, _ = _read_tlv(der, 0)
    if tag != 0x30:
        raise ValueError(f"Expected ASN.1 SEQUENCE at root, got tag 0x{tag:02x}")

    # Detect SPKI: SEQUENCE { SEQUENCE (AlgorithmIdentifier), BIT STRING (RSAPublicKey) }
    first_tag = seq[0]
    if first_tag == 0x30:
        _, _, next_pos = _read_tlv(seq, 0)
        bit_tag, bit_str, _ = _read_tlv(seq, next_pos)
        if bit_tag != 0x03 or len(bit_str) < 2 or bit_str[0] != 0x00:
            raise ValueError("Invalid SPKI BIT STRING wrapping RSA public key")
        pkcs1_der = bit_str[1:]
        _, seq, _ = _read_tlv(pkcs1_der, 0)
    else:
        pkcs1_der = der

    _, n_raw, pos = _read_tlv(seq, 0)
    _, e_raw, _ = _read_tlv(seq, pos)
    n_bytes = n_raw.lstrip(b"\x00")
    e_bytes = e_raw.lstrip(b"\x00")
    digest = hashlib.sha1(_tl_bytes(n_bytes) + _tl_bytes(e_bytes)).digest()
    fingerprint = struct.unpack("<Q", digest[-8:])[0]

    pkcs1_b64 = base64.b64encode(pkcs1_der).decode("ascii")
    wrapped = "\n".join(pkcs1_b64[i : i + 64] for i in range(0, len(pkcs1_b64), 64))
    pkcs1_pem = f"-----BEGIN RSA PUBLIC KEY-----\n{wrapped}\n-----END RSA PUBLIC KEY-----"
    return pkcs1_pem, fingerprint


def c_escape(s: str) -> str:
    return s.replace("\\", "\\\\").replace('"', '\\"').replace("\r", "").replace("\n", "\\n")


def write_if_changed(path: Path, content: str) -> bool:
    if path.exists():
        try:
            if path.read_text(encoding="utf-8") == content:
                return False
        except OSError:
            pass
    path.write_text(content, encoding="utf-8")
    return True


def build_network_security_config(base_url: str) -> str:
    domains = ["localhost", "127.0.0.1"]
    try:
        parsed = urlparse(base_url)
        if parsed.scheme.lower() == "http" and parsed.hostname:
            h = parsed.hostname.strip()
            if h not in domains and re.fullmatch(r"[A-Za-z0-9._-]{1,253}", h):
                domains.append(h)
    except Exception:
        pass
    domain_lines = "\n".join(
        f'        <domain includeSubdomains="false">{d}</domain>' for d in domains
    )
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<network-security-config>\n"
        '    <base-config cleartextTrafficPermitted="false">\n'
        "        <trust-anchors>\n"
        '            <certificates src="system" />\n'
        "        </trust-anchors>\n"
        "    </base-config>\n"
        '    <domain-config cleartextTrafficPermitted="true">\n'
        f"{domain_lines}\n"
        "    </domain-config>\n"
        "</network-security-config>\n"
    )


def main() -> int:
    host = os.environ.get("FDB_MTPROTO_HOST", "").strip() or "127.0.0.1"
    port_raw = os.environ.get("FDB_MTPROTO_PORT", "").strip() or "18802"
    port = int(port_raw)
    base_url = os.environ.get("FDB_PUBLIC_BASE_URL", "").strip() or "http://127.0.0.1:18800"
    pem = os.environ.get("FDB_RSA_PUBKEY_PEM", "").strip() or PLACEHOLDER_RSA_PEM
    version_name = os.environ.get("FDB_VERSION_NAME", "").strip() or "4.0.13"
    version_code = int(os.environ.get("FDB_VERSION_CODE", "").strip() or "4000013")

    # Normalize SPKI or PKCS#1 PEM into PKCS#1 PEM + compute MTProto 64-bit fingerprint
    pem, fingerprint = normalize_to_pkcs1_and_fingerprint(pem)

    # 1. C++ header for tgnet
    cpp_header = ROOT / "TMessagesProj" / "jni" / "tgnet" / "fdb_build_config.h"
    cpp_content = f'''// Auto-generated by scripts/gen_fdb_config.py — DO NOT commit production secrets!
#ifndef FDB_BUILD_CONFIG_H
#define FDB_BUILD_CONFIG_H

#define FDB_DEFAULT_HOST "{c_escape(host)}"
#define FDB_DEFAULT_PORT {port}
#define FDB_RSA_PUBKEY_PEM "{c_escape(pem)}"
#define FDB_RSA_FINGERPRINT 0x{fingerprint:016x}ULL

#endif // FDB_BUILD_CONFIG_H
'''
    cpp_written = write_if_changed(cpp_header, cpp_content)

    # 2. Java constants for FdbConfig / updater
    java_file = (
        ROOT
        / "TMessagesProj"
        / "src"
        / "main"
        / "java"
        / "org"
        / "telegram"
        / "messenger"
        / "FdbBuildConfig.java"
    )
    java_content = f'''package org.telegram.messenger;

// Auto-generated by scripts/gen_fdb_config.py — DO NOT commit production secrets!
public final class FdbBuildConfig {{
    private FdbBuildConfig() {{}}

    public static final String DEFAULT_HOST = "{c_escape(host)}";
    public static final int DEFAULT_PORT = {port};
    public static final String DEFAULT_PUBLIC_BASE_URL = "{c_escape(base_url)}";
    public static final String APP_VERSION_NAME = "{c_escape(version_name)}";
    public static final int APP_VERSION_CODE = {version_code};
}}
'''
    java_written = write_if_changed(java_file, java_content)

    # 3. Scoped Network Security Config (HTTPS by default; allow cleartext only for localhost + explicit HTTP fallback host if configured)
    nsc_file = ROOT / "TMessagesProj" / "src" / "main" / "res" / "xml" / "network_security_config.xml"
    nsc_written = write_if_changed(nsc_file, build_network_security_config(base_url))

    print(
        f"[gen_fdb_config] host_len={len(host)} port={port} "
        f"fingerprint=0x{fingerprint:016x} version={version_name} ({version_code}) "
        f"cpp_changed={cpp_written} java_changed={java_written} nsc_changed={nsc_written}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
