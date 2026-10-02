#!/usr/bin/env python3
"""Generate a quiet synthetic stereo tone into paplay; never record audio."""
import argparse
import math
import struct
import sys

parser = argparse.ArgumentParser()
parser.add_argument("--seconds", type=int, default=8)
args = parser.parse_args()
if not 1 <= args.seconds <= 30:
    parser.error("seconds must be 1..30")
for block in range(args.seconds * 50):
    samples = bytearray()
    for frame in range(960):
        index = block * 960 + frame
        value = int(655 * math.sin(2 * math.pi * 440 * index / 48000))
        samples.extend(struct.pack("<hh", value, value))
    sys.stdout.buffer.write(samples)
