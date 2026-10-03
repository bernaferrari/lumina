#!/usr/bin/env python3
"""Read-only process/kernel observer for an explicitly bounded native CPU soak."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import time


def observe(args):
    spec = importlib.util.spec_from_file_location("native_install", args.installer)
    installer = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(installer)
    identity = installer.verify_runtime(args.source_dir)
    pid = identity["pid"]
    start = time.monotonic()
    wall_start = int(time.time())
    boot = Path("/proc/sys/kernel/random/boot_id").read_text()
    previous_cpu = None
    previous_time = start
    warmup = min(300, args.seconds // 3)
    baseline_rss = baseline_threads = 0
    peak_rss = peak_threads = 0
    os.umask(0o077)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w") as log:
        def emit(record):
            line = json.dumps(record)
            log.write(line + "\n")
            log.flush()
            print(line, flush=True)

        emit(dict(event="started", **identity, seconds=args.seconds))
        while True:
            current = int(installer.ctl("show", installer.SERVICE, "--property=MainPID", "--value").stdout)
            if current != pid or Path("/proc/sys/kernel/random/boot_id").read_text() != boot:
                raise RuntimeError("Host process or computer restarted")
            fields = dict(line.split(":", 1) for line in Path(f"/proc/{pid}/status").read_text().splitlines() if ":" in line)
            rss = int(fields["VmRSS"].split()[0]) * 1024
            threads = int(fields["Threads"].strip())
            # Parenthesized comm can contain spaces; fields after it start at stat's state.
            stat = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
            cpu = (int(stat[11]) + int(stat[12])) / os.sysconf("SC_CLK_TCK")
            now = time.monotonic()
            elapsed = now - start
            cpu_percent = 0 if previous_cpu is None else 100 * (cpu - previous_cpu) / (now - previous_time)
            if elapsed <= warmup or not baseline_rss:
                baseline_rss = max(baseline_rss, rss)
                baseline_threads = max(baseline_threads, threads)
            peak_rss = max(peak_rss, rss)
            peak_threads = max(peak_threads, threads)
            emit(dict(event="sample", elapsedSeconds=round(elapsed, 3), rssBytes=rss,
                      threads=threads, cpuPercent=round(cpu_percent, 2)))
            if elapsed > warmup and (rss > baseline_rss + 128 * 1024 * 1024 or threads > baseline_threads + 4):
                raise RuntimeError("Host exceeded its warmed resource budget")
            if elapsed >= args.seconds:
                break
            previous_cpu, previous_time = cpu, now
            time.sleep(min(60, max(1, args.seconds // 3), args.seconds - elapsed))
        installer.verify_runtime(args.source_dir)
        kernel = subprocess.run(["journalctl", "-k", "--since", f"@{wall_start}", "--no-pager", "-o", "cat"],
                                capture_output=True, text=True, timeout=30, check=True)
        faults = re.findall(r"amdgpu.*(?:reset|timeout|fault)|GPU reset|ring .*timeout", kernel.stdout, re.IGNORECASE)
        if faults:
            raise RuntimeError("AMD fault/reset appeared during the soak")
        emit(dict(event="completed", passed=True, elapsedSeconds=round(time.monotonic() - start, 3),
                  peakRssBytes=peak_rss, peakThreads=peak_threads, amdFaults=0, **identity))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--installer", type=Path, required=True)
    parser.add_argument("--source-dir", type=Path, required=True)
    parser.add_argument("--seconds", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    if not 30 <= arguments.seconds <= 86400:
        parser.error("duration must be between 30 seconds and one day")
    observe(arguments)
