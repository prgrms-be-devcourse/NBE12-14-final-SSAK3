import tempfile
import unittest
from pathlib import Path

from analyze import holding, indexed_leases
from capture import collectors_ready, lease_from_log


class CorrelationTest(unittest.TestCase):
    def test_wait_sample_must_fall_inside_the_same_borrow(self):
        def borrow(start, end):
            return dict(mysql_id=11, acquired_ms=start, returned_ms=end, outcome="returned")

        first = borrow(100, 180)
        first["close_start_ms"] = 175
        second = borrow(180, 300)
        index = indexed_leases([second, first])
        self.assertIs(holding(index, 11, 150, 155), first)
        self.assertIs(holding(index, 11, 201, 215), second)
        self.assertIsNone(holding(index, 11, 178, 185))
        self.assertIsNone(holding(index, 11, 176, 178))
        self.assertIsNone(holding(index, 11, 180, 180))
        self.assertIsNone(holding(index, 12, 150, 155))

    def test_only_structured_fields_enter_lease_artifact(self):
        event = ("c.r.g.m.DatabaseLeaseDiagnostics : REACT_DB_LEASE outcome=returned acquire_start_ms=100 acquired_ms=110 "
                 "returned_ms=160 acquire_us=10000 held_us=50000 held_cpu_us=-1 mysql_id=11 "
                 "source=http method=PUT route=/rooms/{id} operation=PollService.respond "
                 "stage=other dropped_total=0 unexpected=not-for-export")
        row = lease_from_log(event)
        self.assertEqual(row["route"], "/rooms/{id}")
        self.assertNotIn("unexpected", row)
        self.assertIsNone(lease_from_log(event.replace("mysql_id=11", "mysql_id=oops")))
        self.assertIsNone(lease_from_log(event.replace("DatabaseLeaseDiagnostics", "UnrelatedLogger")))
        self.assertIsNone(lease_from_log("ordinary backend log"))

    def test_ready_requires_a_successful_query_and_container_deltas(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            (folder / "cpu.jsonl").write_text('{"host":{},"mysql":{},"backend":{}}\n')
            (folder / "locks.jsonl").write_text('{"kind":"capabilities"}\n')
            self.assertFalse(collectors_ready(folder))
            (folder / "locks.jsonl").write_text('{"kind":"sample","edges":[]}\n')
            self.assertFalse(collectors_ready(folder))
            (folder / "cpu.jsonl").write_text('{"host":{"executing_pct":2},"mysql":{"cpu_cores":0},"backend":{"cpu_cores":0.1}}\n')
            self.assertTrue(collectors_ready(folder))
