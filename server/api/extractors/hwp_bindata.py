"""Detect and unpack embedded HWP binary streams."""

from pathlib import Path
import zlib


def decompress_bindata(raw: bytes) -> bytes:
    try:
        return zlib.decompress(raw, -15)
    except zlib.error:
        return raw


def binary_type(name: str, data: bytes) -> tuple[str, str, bool]:
    suffix = Path(name).suffix.lower()
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png", "image/png", True
    if data.startswith(b"\xff\xd8\xff"):
        return ".jpg", "image/jpeg", True
    if data.startswith(b"BM"):
        return ".bmp", "image/bmp", True
    if data.startswith((b"GIF87a", b"GIF89a")):
        return ".gif", "image/gif", True
    if data.startswith(b"RIFF") and data[8:12] == b"WEBP":
        return ".webp", "image/webp", True
    if data.startswith((b"II*\x00", b"MM\x00*")):
        return ".tiff", "image/tiff", True
    if data.startswith(b"\xd7\xcd\xc6\x9a") or (data[:2] in {b"\x01\x00", b"\x02\x00"} and data[2:6] == b"\x09\x00\x00\x03"):
        return ".wmf", "image/wmf", False
    if data[:4] == b"\x01\x00\x00\x00" and data[40:44] == b" EMF":
        return ".emf", "image/emf", False
    if data.lstrip().startswith(b"<svg") or (data.lstrip().startswith(b"<?xml") and b"<svg" in data):
        return ".svg", "image/svg+xml", False
    if data.startswith(b"%!PS-Adobe"):
        return suffix or ".eps", "application/postscript", False
    if data.startswith(b"\xd0\xcf\x11\xe0") or data[4:12] == b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1":
        return ".ole", "application/x-ole-storage", False
    return suffix or ".bin", "application/octet-stream", False
