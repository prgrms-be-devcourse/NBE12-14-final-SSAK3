import json
from pathlib import Path
import tempfile
import unittest

from analyze import analyze, hold_overlap_ms, interval_coverage, lock_relation, stream_coverage


class AnalysisWindowsTest(unittest.TestCase):
    def test_holds_are_clipped_and_unfinished_outcomes_do_not_create_known_holders(self):
        spanning = {"outcome": "returned", "acquired_ms": 100, "returned_ms": 400, "held_us": 300000}
        self.assertEqual(100, hold_overlap_ms(spanning, 150, 250))
        self.assertEqual(0, hold_overlap_ms(spanning, 0, 100))
        self.assertEqual(0, hold_overlap_ms(spanning, 400, 500))
        self.assertEqual(0, hold_overlap_ms(dict(spanning, outcome="close_error"), 150, 250))
        short = dict(spanning, acquired_ms=200, returned_ms=200, held_us=100)
        self.assertEqual(0.1, hold_overlap_ms(short, 150, 250))

    def test_coverage_clips_and_unions_intervals_and_excludes_missing_cpu_values(self):
        merged = interval_coverage([(0, 20), (15, 25), (30, 80)], 10, 40)
        self.assertEqual(25, merged["coveredMs"])
        self.assertEqual(5, merged["uncoveredMs"])
        self.assertEqual(1, merged["gapCount"])
        stream = [0, 1000, 2000, 3000, 4000]
        cpu = [{"ts_ms": t, "interval_s": 1, "sampling_gap": False,
                "backend": {"cpu_cores": 0}, "host": {"executing_pct": 0},
                "mysql": {"cpu_cores": None if t == 2000 else 0}} for t in stream[1:]]
        coverage = stream_coverage(stream, [0, 1000, 4000], cpu, 1000, 0, 4000)
        self.assertTrue(coverage["pool"]["complete"])
        self.assertTrue(coverage["backendCpu"]["complete"])
        self.assertFalse(coverage["mysqlCpu"]["complete"])
        self.assertEqual(1000, coverage["mysqlCpu"]["uncoveredMs"])
        self.assertEqual(3000, coverage["locks"]["largestGapMs"])

    def test_request_window_spanning_lease_wins_and_missing_stream_breaks_monitoring_claim(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            start = 300_000
            end = 480_000
            meta = {"startMs": 0, "endMs": end, "runId": "test", "complete": True, "lockIntervalS": 1,
                    "poolErrors": 0, "invalidLeaseLines": 0, "leaseLines": 2}
            (root / "capture.json").write_text(json.dumps(meta))
            with (root / "pool.jsonl").open("w") as f:
                for t in range(0, end + 1, 1000):
                    p = [{"name": "hikaricp_connections_" + key, "value": 0} for key in ("active", "pending")]
                    print(json.dumps({"atMs": t, "series": p}), file=f)
            # A long lease starts 1 minute before the measurement and returns after the first vote.
            with (root / "leases.jsonl").open("w") as f:
                for n, offsets in enumerate(((-60_000, 30_000), (16_000, 18_000)), 1):
                    begin, finish = offsets
                    print(json.dumps({"acquire_start_ms": start + begin, "acquired_ms": start + begin,
                                      "returned_ms": start + finish, "acquire_us": 0, "mysql_id": n, "held_cpu_us": 0,
                                      "held_us": (finish - begin) * 1000, "outcome": "returned",
                                      "operation": "task" + str(n)}), file=f)
            report = analyze(root, {"runId": "test", "startEpochMs": start})
            self.assertFalse(report["coversRequestedMonitoringWindow"])
            self.assertTrue(report["monitoringStreamCoverage"]["pool"]["complete"])
            self.assertEqual(["cpu", "locks"], report["missingFiles"])
            self.assertEqual(30_000, report["elapsedHoldRankingOfCapturedLeases"][0]["total_hold_overlap_ms"])
            first_vote = report["voteWindows"][0]
            self.assertEqual(1, first_vote["capturedReturns"])
            self.assertEqual(2, first_vote["capturedOverlappingHolds"])
            self.assertEqual(10_000, first_vote["longestCapturedHoldOverlapMs"])
            self.assertIn("task1", first_vote["longestCapturedRequest"])

    def test_wait_queue_edge_does_not_count_as_a_granted_holder(self):
        self.assertEqual("WAITING_TO_GRANTED", lock_relation("WAITING", "GRANTED"))
        self.assertEqual("WAITING_TO_WAITING", lock_relation("WAITING", "WAITING"))
        self.assertEqual("OTHER_OR_UNKNOWN", lock_relation("WAITING", None))


if __name__ == "__main__":
    unittest.main()
