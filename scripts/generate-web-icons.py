#!/usr/bin/env python3
"""Generate the LuminaFlex app mark for web, extension, and desktop (stdlib only)."""

from __future__ import annotations

import struct
import zlib
from math import hypot
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT_DIRS = [
    ROOT / "app" / "web" / "icons",
    ROOT / "app" / "web" / "extension" / "icons",
]
SIZES = (16, 32, 48, 128, 192, 512)
TRAY_PATHS = (
    ROOT / "app" / "desktop" / "src" / "desktopMain" / "resources" / "tray-icon.png",
    ROOT / "shared" / "ui" / "src" / "desktopMain" / "resources" / "tray-icon.png",
)


def _chunk(tag: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)


def _rounded_box_sdf(x: float, y: float, half_width: float, half_height: float, radius: float) -> float:
    qx = abs(x - 0.5) - half_width + radius
    qy = abs(y - 0.5) - half_height + radius
    return hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - radius


def _segment_distance(x: float, y: float, ax: float, ay: float, bx: float, by: float) -> float:
    dx, dy = bx - ax, by - ay
    length_squared = dx * dx + dy * dy
    projection = 0.0 if length_squared == 0 else max(0.0, min(1.0, ((x - ax) * dx + (y - ay) * dy) / length_squared))
    return hypot(x - (ax + projection * dx), y - (ay + projection * dy))


def _inside_polygon(x: float, y: float, points: tuple[tuple[float, float], ...]) -> bool:
    inside = False
    previous = points[-1]
    for current in points:
        if (current[1] > y) != (previous[1] > y):
            crossing = (previous[0] - current[0]) * (y - current[1]) / (previous[1] - current[1]) + current[0]
            if x < crossing:
                inside = not inside
        previous = current
    return inside


def _polyline_distance(x: float, y: float, points: tuple[tuple[float, float], ...]) -> float:
    return min(
        _segment_distance(x, y, start[0], start[1], end[0], end[1])
        for start, end in zip(points, points[1:])
    )


def _sample(x: float, y: float) -> tuple[float, float, float, float]:
    """Return a single antialiasing sample of the rounded-square brand mark."""
    if _rounded_box_sdf(x, y, 0.46, 0.46, 0.22) > 0:
        return 0.0, 0.0, 0.0, 0.0

    # A cool cobalt-to-indigo field stays distinctive without resembling Cast.
    t = max(0.0, min(1.0, x * 0.58 + y * 0.42))
    red = 72.0 + (105.0 - 72.0) * t
    green = 103.0 + (70.0 - 103.0) * t
    blue = 239.0 + (218.0 - 239.0) * t

    # A restrained bloom gives the mark depth at larger sizes.
    bloom = max(0.0, 1.0 - hypot(x - 0.28, y - 0.2) / 0.55)
    red = min(255.0, red + 14.0 * bloom)
    green = min(255.0, green + 20.0 * bloom)
    blue = min(255.0, blue + 12.0 * bloom)

    top_left_frame = _polyline_distance(
        x,
        y,
        ((0.68, 0.24), (0.40, 0.24), (0.33, 0.26), (0.27, 0.33), (0.24, 0.40), (0.24, 0.68)),
    ) < 0.042
    bottom_right_frame = _polyline_distance(
        x,
        y,
        ((0.32, 0.76), (0.60, 0.76), (0.67, 0.74), (0.73, 0.67), (0.76, 0.60), (0.76, 0.32)),
    ) < 0.042
    spark = _inside_polygon(
        x,
        y,
        (
            (0.50, 0.38),
            (0.53, 0.47),
            (0.62, 0.50),
            (0.53, 0.53),
            (0.50, 0.62),
            (0.47, 0.53),
            (0.38, 0.50),
            (0.47, 0.47),
        ),
    )
    if top_left_frame or bottom_right_frame or spark:
        return 244.0, 247.0, 255.0, 255.0
    return red, green, blue, 255.0


def _pixel(x: int, y: int, size: int) -> tuple[int, int, int, int]:
    samples = 3
    channels = [0.0, 0.0, 0.0, 0.0]
    for sample_y in range(samples):
        for sample_x in range(samples):
            sx = (x + (sample_x + 0.5) / samples) / size
            sy = (y + (sample_y + 0.5) / samples) / size
            rgba = _sample(sx, sy)
            alpha = rgba[3] / 255.0
            for index in range(3):
                channels[index] += rgba[index] * alpha
            channels[3] += rgba[3]
    divisor = samples * samples
    alpha = channels[3] / divisor
    if alpha == 0:
        return 0, 0, 0, 0
    return (
        round(channels[0] / divisor * 255.0 / alpha),
        round(channels[1] / divisor * 255.0 / alpha),
        round(channels[2] / divisor * 255.0 / alpha),
        round(alpha),
    )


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
        if out_dir.name == "icons" and out_dir.parent.name == "extension":
            # The extension manifest expects names without a hyphen.
            for size in (16, 32, 48, 128):
                src = out_dir / f"icon-{size}.png"
                dst = out_dir / f"icon{size}.png"
                dst.write_bytes(src.read_bytes())
    for tray_path in TRAY_PATHS:
        write_png(tray_path, 32)
    print("Generated icons in:", ", ".join(str(d) for d in (*OUT_DIRS, *TRAY_PATHS)))


if __name__ == "__main__":
    main()
