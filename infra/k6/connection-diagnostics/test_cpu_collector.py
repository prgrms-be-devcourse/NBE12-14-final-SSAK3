"""Deterministic kernel fixtures for cpu.py. Run with python3 -m unittest test_cpu_collector."""
import tempfile
import unittest
from pathlib import Path

import cpu


class CpuCollectorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.proc = self.root / "proc"
        self.identifier = "a" * 64
        self.pid = 246

    def put(self, path, text):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def container(self, mount_lines, membership):
        self.put(self.proc / "self/mountinfo", "\n".join(mount_lines))
        self.put(self.proc / str(self.pid) / "cgroup", membership)
        container = cpu.Container("fixture", self.proc, cpu.cgroup_mounts(self.proc))
        container.target = (self.identifier, self.pid)
        container.retry_at = float("inf")
        return container

    def test_v2_systemd_with_subtree_mount_and_space(self):
        mount = self.root / "nested cgroup"
        group = mount / ("docker-" + self.identifier + ".scope")
        escaped = mount.as_posix().replace(" ", r"\040")
        container = self.container(
            [f"99 1 0:37 /system.slice {escaped} rw - cgroup2 cgroup rw"],
            f"0::/system.slice/{group.name}")
        def write_counters(usage, throttled):
            self.put(group / "cpu.stat", f"usage_usec {usage}\nthrottled_usec {throttled}\nnr_periods 10\nnr_throttled 2\n")
        write_counters(100, 0)
        start = container.sample(1)
        write_counters(2_000_100, 150_000)
        now = container.sample(2)
        row = cpu.container_metrics(now, start, 2, 2)
        self.assertEqual((row["cpu_cores"], row["host_capacity_pct"], row["throttled_ms"]), (1, 50, 150))
        self.assertEqual(row["cgroup_version"], 2)
        self.assertIsNone(row["psi_some_pct"])
        self.assertIsNone(cpu.container_metrics(now, {**start, "identity": "old"}, 2, 2)["cpu_cores"])
        self.put(self.proc / str(self.pid) / "cgroup", "0::/\n")
        row = cpu.container_metrics(container.sample(3), now, 1, 2)
        self.assertEqual(row["status"], "unavailable")
        self.assertIsNone(row["cpu_cores"])

    def test_hybrid_prefers_active_v1_controllers_for_throttle(self):
        cpu_mount, acct_mount = self.root / "cpu", self.root / "acct"
        v2_mount = self.root / "unified"
        group = Path("docker") / self.identifier
        container = self.container([
            f"22 1 0:2 / {cpu_mount.as_posix()} rw - cgroup none rw,cpu",
            f"33 1 0:3 / {acct_mount.as_posix()} rw - cgroup none rw,cpuacct",
            f"44 1 0:4 / {v2_mount.as_posix()} rw - cgroup2 none rw",
        ], f"2:cpu:/{group.as_posix()}\n3:cpuacct:/{group.as_posix()}\n0::/{group.as_posix()}")
        self.put(v2_mount / group / "cpu.stat", "usage_usec 42\n")
        self.put(cpu_mount / group / "cpu.stat", "nr_throttled 1\nthrottled_time 8000000\n")
        self.put(acct_mount / group / "cpuacct.usage", "450000000")
        start = container.sample(0)
        self.put(acct_mount / group / "cpuacct.usage", "1450000000")
        self.put(cpu_mount / group / "cpu.stat", "nr_throttled 3\nthrottled_time 18000000")
        row = cpu.container_metrics(container.sample(1), start, 1, 2)
        self.assertEqual((row["cgroup_version"],row["cpu_cores"],row["throttled_periods"],row["throttled_ms"]), (1,1,2,10))
        self.put(acct_mount / group / "cpuacct.usage", "1")
        self.assertIsNone(cpu.container_metrics(container.sample(2), start, 1, 2)["cpu_cores"])

    def test_host_cpu_tick_denominator_excludes_guest_and_uses_actual_elapsed(self):
        def write_host(ticks, pressure):
            self.put(self.proc / "stat", "cpu  " + ticks + "\ncpu0 0\ncpu2 0\nprocs_running 3\n")
            self.put(self.proc / "pressure/cpu", f"some avg10=0 avg60=0 avg300=0 total={pressure}\n")
        write_host("100 1 5 220 9 3 1 2 98 1", 200)
        before = cpu.host_sample(self.proc)
        write_host("140 1 5 240 19 3 1 32 135 1", 500200)
        result = cpu.host_metrics(cpu.host_sample(self.proc), before, 2)
        self.assertEqual((result["online_vcpus"],result["runnable_tasks"]), (2,3))
        self.assertEqual((result["nonidle_pct"],result["executing_pct"],result["iowait_pct"],result["steal_pct"]), (80,40,10,30))
        self.assertEqual(result["psi_some_pct"],25)


if __name__ == "__main__":
    unittest.main()
