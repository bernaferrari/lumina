#!/usr/bin/env python3
"""Read only the test host's virtual device; verify a native F24 press/release."""
import argparse
import os
import select
import struct
import time
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--host-pid", type=int, required=True)
parser.add_argument("--seconds", type=int, default=40)
parser.add_argument("--pairs", type=int, default=1)
args = parser.parse_args()
if args.host_pid <= 0 or not 1 <= args.seconds <= 60 or not 1 <= args.pairs <= 8:
    parser.error("invalid host PID or duration")
deadline = time.monotonic() + args.seconds
prefix = f"lumina-remote-input-p{args.host_pid}-"
event = struct.Struct("@llHHi")
observed = []
expected = [1, 0] * args.pairs
fd = None
try:
    while fd is None and time.monotonic() < deadline:
        for name in Path("/sys/class/input").glob("event*/device/name"):
            try:
                if name.read_text().strip().startswith(prefix):
                    # Never open physical keyboard devices or another host's device.
                    fd = os.open(f"/dev/input/{name.parent.parent.name}", os.O_RDONLY | os.O_NONBLOCK)
                    break
            except FileNotFoundError:
                continue
        if fd is None:
            time.sleep(0.05)
    if fd is None:
        raise RuntimeError("test host did not create a virtual input device")
    while time.monotonic() < deadline:
        ready, _, _ = select.select([fd], [], [], min(0.25, deadline - time.monotonic()))
        if not ready:
            continue
        raw = os.read(fd, event.size * 64)
        if not raw:
            break
        if len(raw) % event.size:
            raise RuntimeError("truncated kernel input event")
        for offset in range(0, len(raw), event.size):
            _, _, kind, code, value = event.unpack_from(raw, offset)
            if kind == 1 and code == 194:  # EV_KEY, KEY_F24
                observed.append(value)
        if observed == expected:
            print(f"native_keyboard F24 kernel_press_release=verified pairs={args.pairs}")
            break
    if observed != expected:
        raise RuntimeError("native keyboard did not deliver F24 press and release")
finally:
    if fd is not None:
        os.close(fd)
