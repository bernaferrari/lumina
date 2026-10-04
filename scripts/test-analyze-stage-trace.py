#!/usr/bin/env python3
"""Check clock isolation, loss accounting, exact queue joins and hostile bounds."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("stage_trace", Path(__file__).with_name("analyze-stage-trace.py"))
trace = importlib.util.module_from_spec(spec)
spec.loader.exec_module(trace)


def event(stage, start, duration=0, owner=1, pts=42, outcome="Success"):
    return dict(stage=stage, start_ns=start, duration_ns=duration, owner=owner,
                source_pts_us=pts, outcome=outcome, detail=[0, 0, 0, 0])


def header(anchor=0):
    return dict(schema=1, kind="header", clock="process-local-monotonic", event_limit=16, wall_anchor_ns=anchor)


class TraceAnalysisTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.path = Path(self.temporary.name) / "private.jsonl"

    def tearDown(self):
        self.temporary.cleanup()

    def write(self, rows):
        self.path.write_text("".join(json.dumps(row) + "\n" for row in rows))

    def test_same_process_queue_wait_never_compares_wall_anchor_or_other_owner(self):
        rows = [header(2**63), event("QueueAdmit", 10_000_000, 1_000_000), event("QueuePop", 31_000_000),
                event("QueuePop", 999_000_000, owner=2)]
        self.write(rows)
        result = trace.summarize(self.path)
        self.assertEqual(result["same_process_queue_wait"], [dict(owner=1, exact_joins=1, p50_ms=20.0, p95_ms=20.0, p99_ms=20.0)])
        self.write([header(1), *rows[1:]])
        self.assertEqual(trace.summarize(self.path)["same_process_queue_wait"], result["same_process_queue_wait"])

    def test_repeated_pts_rejection_and_cancellation_cannot_become_successful_latency(self):
        self.write([header(), event("QueueAdmit", 1), event("QueueAdmit", 2), event("QueuePop", 5),
                    event("Decode", 1, 90_000_000, outcome="Cancelled"), event("QueueAdmit", 1, pts=43, outcome="Rejected"),
                    event("QueuePop", 5, pts=43)])
        result = trace.summarize(self.path)
        self.assertEqual(result["same_process_queue_wait"], [])
        self.assertEqual(result["ambiguous_or_reordered_queue_joins"], 1)
        decode = next(row for row in result["stages"] if row["stage"] == "Decode")
        self.assertIsNone(decode["successful_local_span"])
        self.assertEqual(decode["outcomes"], {"Cancelled": 1})

    def test_partial_checkpoint_does_not_claim_final_loss_count(self):
        self.write([header(), event("VideoWrite", 1), dict(kind="checkpoint", monotonic_ns=3, written=1, dropped=2, completed_attempts=3)])
        result = trace.summarize(self.path)
        self.assertFalse(result["recording_complete"])
        self.assertIsNone(result["final_dropped"])
        self.write([header(), event("VideoWrite", 1), dict(kind="footer", monotonic_ns=3, written=1, dropped=2, completed_attempts=3)])
        self.assertEqual(trace.summarize(self.path)["final_dropped"], 2)

    def test_quic_diagnostic_stages_preserve_owners_and_final_loss_accounting(self):
        stages = (
            "QuicEndpoint", "QuicConnection", "QuicStream", "QuicDriverSchedule",
            "QuicHeartbeat", "QuicPath", "QuicLoss", "QuicUdpCounters",
            "QuicStreamCounters", "QuicCreditCounters", "QuicSocketSend",
            "QuicSocketRecv", "QuicSocketWritable", "QuicStreamPrepared",
            "QuicStreamIngress", "ReceiptRange", "ReceiptReadRange", "ReceiptPoll",
        )
        events = [event(stage, index, pts=0) for index, stage in enumerate(stages, 1)]
        events.append(event("QuicHeartbeat", 99, owner=2, pts=0))
        self.write([
            {**header(), "event_limit": 32}, *events,
            dict(kind="footer", monotonic_ns=100, written=len(events), dropped=2, completed_attempts=len(events) + 2),
        ])
        result = trace.summarize(self.path)
        self.assertEqual(result["events"], len(events))
        self.assertEqual({row["stage"] for row in result["stages"]}, set(stages))
        self.assertEqual({row["owner"] for row in result["stages"] if row["stage"] == "QuicHeartbeat"}, {1, 2})
        self.assertEqual(result["same_process_queue_wait"], [])
        self.assertTrue(result["recording_complete"])
        self.assertEqual(result["final_dropped"], 2)

    def test_malformed_and_unbounded_data_fail_before_reporting(self):
        for row in [event("unknown", 1), event([], 1), event("Decode", True), event("Decode", -1), event("Decode", 1, 2**64),
                    {**event("Decode", 1), "payload": "must never be echoed"}]:
            self.write([header(), row])
            with self.assertRaises(ValueError):
                trace.summarize(self.path)
        self.write([header(), event("Decode", 1), dict(kind="footer", monotonic_ns=3, written=1, dropped=2, completed_attempts=1)])
        with self.assertRaises(ValueError):
            trace.summarize(self.path)
        self.path.write_bytes(b"x" * (trace.MAX_LINE + 1))
        with self.assertRaises(ValueError):
            trace.summarize(self.path)


if __name__ == "__main__":
    unittest.main()
