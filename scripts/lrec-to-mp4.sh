#!/usr/bin/env bash
# Convert a LuminaFlex session recording directory to MP4 via ffmpeg.
#
# Usage:
#   ./scripts/lrec-to-mp4.sh ~/.luminaflex/recordings/<session-id>
#
# Requires ffmpeg on PATH (Homebrew: brew install ffmpeg).
# Writes <recording-dir>/session.mp4 and intermediate frames/ + audio.wav.

set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <recording-directory>" >&2
  exit 1
fi

RECORDING_DIR="$(cd "$1" && pwd)"
VIDEO_LREC="$RECORDING_DIR/video.lrec"
AUDIO_LREC="$RECORDING_DIR/audio.lrec"
FRAMES_DIR="$RECORDING_DIR/frames"
OUTPUT="$RECORDING_DIR/session.mp4"

if [[ ! -f "$VIDEO_LREC" ]]; then
  echo "Missing video.lrec in $RECORDING_DIR" >&2
  exit 1
fi

if ! command -v ffmpeg >/dev/null 2>&1; then
  echo "ffmpeg not found — install ffmpeg and retry" >&2
  exit 1
fi

python3 - "$VIDEO_LREC" "$FRAMES_DIR" "$AUDIO_LREC" "$OUTPUT" <<'PY'
import struct
import subprocess
import sys
from pathlib import Path

video_path, frames_dir, audio_path, output_path = map(Path, sys.argv[1:5])
frames_dir.mkdir(parents=True, exist_ok=True)

with video_path.open("rb") as video:
    magic = video.read(5)
    if magic != b"LREC1":
        raise SystemExit("video.lrec: expected LREC1 header")
    frame = 0
    width = height = 0
    while True:
        header = video.read(24)
        if not header:
            break
        if len(header) < 24:
            raise SystemExit("video.lrec: truncated frame header")
        _, width, height, stride, size = struct.unpack(">qiiii", header)
        data = video.read(size)
        if len(data) != size:
            raise SystemExit("video.lrec: truncated frame payload")
        if stride == width * 4:
            rgba = data
        else:
            rgba = bytearray(width * height * 4)
            row_bytes = width * 4
            for row in range(height):
                src = row * stride
                dst = row * row_bytes
                rgba[dst:dst + row_bytes] = data[src:src + row_bytes]
        (frames_dir / f"{frame:06d}.rgba").write_bytes(rgba)
        frame += 1

if frame == 0 or width <= 0 or height <= 0:
    raise SystemExit("video.lrec: no frames decoded")

wav_path = audio_path.with_suffix(".wav")
if audio_path.exists():
    with audio_path.open("rb") as audio:
        if audio.read(5) != b"LREC1":
            raise SystemExit("audio.lrec: expected LREC1 header")
        chunks = []
        sample_rate = 48_000
        channels = 2
        while True:
            header = audio.read(20)
            if not header:
                break
            if len(header) < 20:
                raise SystemExit("audio.lrec: truncated audio header")
            _, sample_rate, channels, size = struct.unpack(">qiii", header)
            samples = audio.read(size)
            if len(samples) != size:
                raise SystemExit("audio.lrec: truncated audio payload")
            chunks.append(samples)
        if chunks:
            pcm = b"".join(chunks)
            byte_rate = sample_rate * channels * 2
            header = struct.pack(
                "<4sI4s4sIHHIIHH4sI",
                b"RIFF",
                36 + len(pcm),
                b"WAVE",
                b"fmt ",
                16,
                1,
                channels,
                sample_rate,
                byte_rate,
                channels * 2,
                16,
                b"data",
                len(pcm),
            )
            wav_path.write_bytes(header + pcm)

cmd = [
    "ffmpeg", "-y",
    "-framerate", "30",
    "-f", "rawvideo",
    "-pix_fmt", "rgba",
    "-s", f"{width}x{height}",
    "-i", str(frames_dir / "%06d.rgba"),
]
if wav_path.exists():
    cmd += ["-i", str(wav_path), "-c:a", "aac", "-shortest"]
cmd += ["-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", str(output_path)]
subprocess.run(cmd, check=True)
print(output_path)
PY