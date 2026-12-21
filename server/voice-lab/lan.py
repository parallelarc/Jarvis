"""Private IPv4 only. Pin the development TLS certificate in the Lab client."""
import ipaddress
import os
from pathlib import Path
import shutil
import ssl
import subprocess

SETTINGS = Path(__file__).resolve().parents[2] / "secrets"
CERT = SETTINGS / "voice-lan.crt"
KEY = SETTINGS / "voice-lan.key"
HOST = SETTINGS / "voice-lan.host"
PORT = 18768
NAME = "visor-lab.invalid"
LOCAL = tuple(ipaddress.ip_network(s) for s in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def address():
    try:
        result = subprocess.run(["/usr/sbin/ipconfig", "getifaddr", "en0"], capture_output=True, text=True, timeout=2)
        if result.returncode:
            return None
        ip = ipaddress.IPv4Address(result.stdout.strip())
        return str(ip) if any(ip in net for net in LOCAL) else None
    except (ipaddress.AddressValueError, OSError, subprocess.SubprocessError):
        return None


def provision():
    SETTINGS.mkdir(parents=True, exist_ok=True)
    if CERT.exists() != KEY.exists():
        raise RuntimeError("Incomplete TLS key pair")
    if not CERT.exists():
        openssl = shutil.which("openssl")
        if not openssl:
            raise RuntimeError("OpenSSL 3 required")
        mask = os.umask(0o077)
        try:
            subprocess.run([openssl, "req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                            "-x509", "-nodes", "-days", "730", "-sha256", "-subj", f"/CN={NAME}",
                            "-addext", f"subjectAltName=DNS:{NAME}", "-addext", "extendedKeyUsage=serverAuth",
                            "-addext", "basicConstraints=critical,CA:FALSE",
                            "-keyout", str(KEY), "-out", str(CERT)], check=True)
        finally:
            os.umask(mask)
    local = address()
    if local:
        HOST.write_text(local)
    print("Wi-Fi address:", local or "not connected")


def tls():
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(CERT, KEY)
    return context


if __name__ == "__main__":
    provision()
