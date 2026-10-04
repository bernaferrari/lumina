#!/usr/bin/env python3
"""Summarize bounded native stage traces without comparing process clocks."""

import argparse
from collections import Counter, defaultdict
import hashlib
import json
import math
from pathlib import Path


STAGES = frozenset((
    "CapturePublish CreditWait ReceiptRead BroadcastRead KeyframeSkip VideoWrite Pacing "
    "VideoHeaderRead VideoBodyRead ReceiptWrite Decrypt RecoveryEnqueue QueueAdmit QueuePop "
    "Decode FramePublish ConnectionStats FlowCredit QuicEndpoint QuicConnection QuicStream "
    "QuicDriverSchedule QuicHeartbeat QuicPath QuicLoss QuicUdpCounters QuicStreamCounters "
    "QuicCreditCounters QuicSocketSend QuicSocketRecv QuicSocketWritable QuicStreamPrepared "
    "QuicStreamIngress ReceiptRange ReceiptReadRange ReceiptPoll"
).split())
OUTCOMES = frozenset("Success NoOutput Rejected Error Cancelled".split())
MAX_EVENTS = 262144
MAX_BYTES = 128 * 1024 * 1024
MAX_ROWS = MAX_EVENTS + 4096
MAX_LINE = 4096


def unsigned(value):
    return type(value) is int and 0 <= value < 2**64


def percentiles(values):
    ordered = sorted(values)
    return {
        f"p{p}_ms": round(ordered[max(0, math.ceil(len(ordered) * p / 100) - 1)] / 1_000_000, 6)
        for p in (50, 95, 99)
    } if ordered else None


def read_trace(path):
    if not path.is_file() or path.stat().st_size > MAX_BYTES:
        raise ValueError("Expected a bounded regular trace file")
    digest = hashlib.sha256()
    events, header, checkpoint, footer = [], None, None, None
    with path.open("rb") as source:
        for number in range(1, MAX_ROWS + 1):
            raw = source.readline(MAX_LINE + 1)
            if not raw:
                break
            digest.update(raw)
            if len(raw) > MAX_LINE or not raw.endswith(b"\n") or footer:
                raise ValueError(f"Invalid or incomplete trace row {number}")
            try:
                row = json.loads(raw)
            except (ValueError, UnicodeError) as error:
                raise ValueError(f"Invalid trace row {number}") from error
            if not isinstance(row, dict):
                raise ValueError(f"Invalid trace row {number}")
            if header is None:
                if row.get("kind") != "header" or type(row.get("schema")) is not int or row.get("schema") != 1 or row.get("clock") != "process-local-monotonic":
                    raise ValueError("Unsupported stage trace header")
                limit = row.get("event_limit")
                if not unsigned(limit) or not 1 <= limit <= MAX_EVENTS:
                    raise ValueError("Invalid stage trace event limit")
                header = row
            elif row.get("kind") in ("checkpoint", "footer"):
                if set(row) != {"kind", "monotonic_ns", "written", "dropped", "completed_attempts"} or not all(unsigned(row.get(key)) for key in ("monotonic_ns", "written", "dropped", "completed_attempts")):
                    raise ValueError(f"Invalid trace accounting row {number}")
                if row["written"] != len(events) or row["written"] > row["completed_attempts"]:
                    raise ValueError(f"Inconsistent trace accounting row {number}")
                if checkpoint and any(row[key] < checkpoint[key] for key in ("monotonic_ns", "written", "completed_attempts")):
                    raise ValueError(f"Regressing trace accounting row {number}")
                checkpoint = row
                if row["kind"] == "footer":
                    if row["written"] + row["dropped"] != row["completed_attempts"]:
                        raise ValueError("Inconsistent final trace accounting")
                    footer = row
            else:
                if (set(row) != {"start_ns", "duration_ns", "owner", "source_pts_us", "stage", "outcome", "detail"}
                        or len(events) >= header["event_limit"] or not isinstance(row.get("stage"), str) or row.get("stage") not in STAGES
                        or not isinstance(row.get("outcome"), str) or row.get("outcome") not in OUTCOMES
                        or not all(unsigned(row.get(key)) for key in ("start_ns", "duration_ns", "owner", "source_pts_us"))
                        or not isinstance(row.get("detail"), list) or len(row["detail"]) != 4
                        or not all(unsigned(value) for value in row["detail"])):
                    raise ValueError(f"Invalid stage event row {number}")
                events.append(row)
        else:
            raise ValueError("Stage trace row bound exceeded")
    if header is None:
        raise ValueError("Empty stage trace")
    return events, checkpoint, footer, digest.hexdigest()


def summarize(path):
    events, checkpoint, footer, digest = read_trace(path)
    groups = defaultdict(list)
    admissions = defaultdict(list)
    pops = defaultdict(list)
    for event in events:
        groups[(event["owner"], event["stage"])].append(event)
        key = (event["owner"], event["source_pts_us"])
        if key[1] and event["outcome"] == "Success":
            if event["stage"] == "QueueAdmit":
                admissions[key].append(event["start_ns"] + event["duration_ns"])
            elif event["stage"] == "QueuePop":
                pops[key].append(event["start_ns"])
    queue_waits = defaultdict(list)
    ambiguous = 0
    for key in admissions.keys() & pops.keys():
        # Repeated PTS (or repeated admission) cannot identify an exact packet.
        if len(admissions[key]) != 1 or len(pops[key]) != 1 or pops[key][0] < admissions[key][0]:
            ambiguous += 1
        else:
            queue_waits[key[0]].append(pops[key][0] - admissions[key][0])
    stages = []
    for (owner, stage), rows in sorted(groups.items()):
        completed = [row["duration_ns"] for row in rows if row["outcome"] == "Success"]
        stages.append({"owner": owner, "stage": stage, "count": len(rows),
                       "outcomes": dict(sorted(Counter(row["outcome"] for row in rows).items())),
                       "successful_local_span": percentiles(completed)})
    longest = sorted((row for row in events if row["outcome"] == "Success"),
                     key=lambda row: row["duration_ns"], reverse=True)[:10]
    return {
        "file": path.name, "sha256": digest, "events": len(events),
        "recording_complete": footer is not None,
        "final_dropped": footer["dropped"] if footer else None,
        "last_checkpoint": checkpoint,
        "stages": stages,
        "same_process_queue_wait": [{"owner": owner, "exact_joins": len(values), **percentiles(values)}
                                    for owner, values in sorted(queue_waits.items())],
        "ambiguous_or_reordered_queue_joins": ambiguous,
        "longest_successful_local_spans": longest,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("traces", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        report = {"schema": 1, "clock_comparison": "none; every file and owner is separate",
                  "claims": "local spans and exact queue PTS joins only; not delivery, presentation, first-changed capture or input-to-photon",
                  "traces": [summarize(path) for path in args.traces]}
    except (OSError, ValueError) as error:
        parser.exit(1, f"Stage trace analysis failed: {error}\n")
    print(json.dumps(report, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
