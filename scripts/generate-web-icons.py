#!/usr/bin/env python3
"""Generate LuminaFlex PNG icons for PWA and Chrome extension (stdlib only)."""

from __future__ import annotations

import struct
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT_DIRS = [
    ROOT / "app" / "web" / "icons",
    ROOT / "app" / "web" / "extension" / "icons",
]
SIZES = (16, 32, 48, 128, 192, 512)


def _chunk(tag: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)


def _pixel(x: int, y: int, size: int) -> tuple[int, int, int, int]:
    """Brand gradient square with soft highlight."""
    t = (x + y) / max(1, (size - 1) * 2)
    r = int(77 + (155 - 77) * t)
    g = int(143 + (123 - 143) * t)
    b = int(255 + (107 - 255) * t)
    edge = min(x, y, size - 1 - x, size - 1 - y) / max(1, size * 0.08)
    shine = max(0.0, 1.0 - ((x - size * 0.28) ** 2 + (y - size * 0.22) ** 2) / (size * size * 0.08))
    r = min(255, int(r + 40 * shine))
    g = min(255, int(g + 35 * shine))
    b = min(255, int(b + 25 * shine))
    if edge < 1:
        fade = max(0.0, edge)
        r = int(r * fade)
        g = int(g * fade)
        b = int(b * fade)
    return r, g, b, 255


def write_png(path: Path, size: int) -> None:
    rows = []
    for y in range(size):
        row = b"\x00"
        for x in range(size):
            r, g, b, a = _pixel(x, y, size)
            row += bytes((r, g, b, a))
        rows.append(row)
    raw = b"".join(rows)
    compressed = zlib.compress(raw, 9)
    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n"
    png += _chunk(b"IHDR", ihdr)
    png += _chunk(b"IDAT", compressed)
    png += _chunk(b"IEND", b"")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(png)


def main() -> None:
    for out_dir in OUT_DIRS:
        out_dir.mkdir(parents=True, exist_ok=True)
        for size in SIZES:
            write_png(out_dir / f"icon-{size}.png", size)
        # Extension manifest expects these names
        for size in (16, 32, 48, 128):
            src = out_dir / f"icon-{size}.png"
            dst = out_dir / f"icon{size}.png"
            dst.write_bytes(src.read_bytes())
    print("Generated icons in:", ", ".join(str(d) for d in OUT_DIRS))


if __name__ == "__main__":
    main()