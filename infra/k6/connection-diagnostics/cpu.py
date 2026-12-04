"""Sample CPU on the Linux host that runs the Docker daemon. Output is JSON Lines.

Each row has UTC epoch ts_ms, actual monotonic interval_s, sampling_gap and
host/backend/mysql objects. The first row is a baseline. Gauge values describe
the end of the interval. Percentages and cores are means over the actual interval.
sampling_gap marks intervals longer than 1.5 times the requested interval.
A null metric is unavailable, lacks a baseline, or had a counter reset.
Host nonidle_pct includes iowait and steal; executing_pct excludes both.
Container cpu_cores is CPU seconds/wall second across all container processes.
throttled_ms is the change in cumulative cgroup throttle time, which can exceed
wall time. psi_some_pct is the fraction of wall time with runnable work
waiting for a CPU. Linux cgroup v1 and v2 are supported.
"""
import argparse
import json
import math
import re
import subprocess
import sys
import threading
import time
from pathlib import Path


def read(path):
    try:
        return path.read_text(encoding="utf-8", errors="surrogateescape")
    except (OSError, UnicodeError):
        return ""


def counter(text):
    return int(text) if text.isascii() and text.isdigit() else None


def fields(text):
    return {f[0]: int(f[1]) for line in text.splitlines() if len(f := line.split()) == 2 and f[1].isdigit()}


def psi_total(path):
    for line in read(path).splitlines():
        if line.startswith("some "):
            for item in line.split()[1:]:
                if item.startswith("total="):
                    return counter(item[6:])
    return None


def delta(now, before):
    if now is not None and before is not None and now >= before:
        return now - before
    return None


def rate(numerator, denominator, scale=1):
    if numerator is None or not denominator:
        return None
    return round(scale * numerator / denominator, 4)


def host_sample(proc):
    text = read(proc / "stat")
    raw_ticks = re.search(r"^cpu\s+([0-9 \t]+)$", text, re.MULTILINE)
    ticks = list(map(int, raw_ticks[1].split()[:8])) if raw_ticks else []
    # user, nice, system, idle, iowait, irq, softirq, steal. Guest is already in user/nice.
    vcpus = len(re.findall(r"^cpu\d+\s", text, re.MULTILINE))
    return {"ticks": ticks if len(ticks) == 8 else None, "online_vcpus": vcpus or None,
            "runnable_tasks": fields(text).get("procs_running"), "psi_us": psi_total(proc / "pressure/cpu")}


def host_metrics(now, before, elapsed):
    row = {"status": "ok" if now["ticks"] else "unavailable",
           "online_vcpus": now["online_vcpus"], "runnable_tasks": now["runnable_tasks"]}
    current, previous = now["ticks"], before.get("ticks")
    diffs = []
    if current and previous and now["online_vcpus"] == before.get("online_vcpus"):
        diffs = [delta(a, b) for a, b in zip(current, previous)]
    valid = diffs and None not in diffs
    total = sum(diffs) if valid else None
    row.update(nonidle_pct=rate(total - diffs[3] if valid else None, total, 100),
               executing_pct=rate(sum(diffs[i] for i in (0, 1, 2, 5, 6)) if valid else None, total, 100),
               iowait_pct=rate(diffs[4] if valid else None, total, 100),
               steal_pct=rate(diffs[7] if valid else None, total, 100),
               psi_some_pct=rate(delta(now["psi_us"], before.get("psi_us")), elapsed, 0.0001))
    return row


def unescape_mount(text):
    return re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), text)


def cgroup_mounts(proc):
    mounts = []
    for line in read(proc / "self/mountinfo").splitlines():
        left, sep, right = line.partition(" - ")
        pre, post = left.split(), right.split()
        if sep and len(pre) >= 5 and len(post) >= 3 and post[0] in ("cgroup", "cgroup2"):
            controllers = {""} if post[0] == "cgroup2" else set(post[2].split(","))
            mounts.append((Path(unescape_mount(pre[3])), Path(unescape_mount(pre[4])), controllers))
    return mounts


def cgroup_dirs(proc, pid, container_id, mounts):
    """Resolve actual membership through this host's mounted cgroup hierarchy."""
    dirs = {}
    for line in read(proc / str(pid) / "cgroup").splitlines():
        parts = line.split(":", 2)
        if len(parts) != 3 or not parts[2].startswith("/"):
            continue
        path = Path(parts[2])
        if ".." in path.parts or not any(p == container_id or p == "docker-" + container_id + ".scope" for p in path.parts):
            # Docker Desktop/remote contexts can return a PID from another host.
            # Never attribute the local root or a reused non-container PID to the service.
            continue
        for controller in parts[1].split(","):
            if controller not in ("", "cpu", "cpuacct", "cpuset"):
                continue
            candidates = [(root, mount) for root, mount, ctrls in mounts
                          if controller in ctrls and (path == root or root in path.parents)]
            for root, mount in sorted(candidates, key=lambda p: len(p[0].parts), reverse=True):
                target = mount / path.relative_to(root)
                if target.is_dir():
                    dirs[controller] = target
                    break
    return dirs


class Container:
    def __init__(self, name, proc, mounts):
        self.name, self.proc, self.mounts = name, proc, mounts
        self.target = None
        self.retry_at = 0.0
        self.refresh = None

    def identify(self):
        try:
            result = subprocess.run(["docker", "inspect", "--type", "container", "--format",
                "{{.Id}} {{.State.Pid}}", "--", self.name], capture_output=True,
                stdin=subprocess.DEVNULL, text=True, timeout=2, check=True)
            ident, pid = result.stdout.strip().split()
            if re.fullmatch(r"[0-9a-f]{64}", ident) and pid.isdigit() and int(pid) > 0:
                self.target = (ident, int(pid))
        except (OSError, ValueError, subprocess.SubprocessError):
            pass

    def sample(self, now):
        identifier, pid = self.target or ("", 0)
        dirs = cgroup_dirs(self.proc, pid, identifier, self.mounts) if pid else {}
        if not dirs and now >= self.retry_at:
            # A stalled Docker daemon must not delay host or other container samples.
            if self.refresh is None or not self.refresh.is_alive():
                self.refresh = threading.Thread(target=self.identify, daemon=True)
                self.refresh.start()
            self.retry_at = now + 5
        if not dirs:
            return {"status": "unavailable", "reason": "no_matching_running_container_cgroup"}
        v2 = dirs.get("")
        # A hybrid kernel may expose v2 accounting and delegate CPU quotas
        # to v1. In that case nr_throttled and throttled_time live under v1.
        cpu = dirs.get("cpu") or v2
        account = dirs.get("cpuacct") or v2
        if not (cpu or account):
            return {"status": "unavailable", "reason": "no_cpu_controller"}
        stats = fields(read(cpu / "cpu.stat")) if cpu else {}
        if account and account == v2:
            accounting = stats if cpu == account else fields(read(account / "cpu.stat"))
            usage = accounting.get("usage_usec")
            usage_ns = usage * 1000 if usage is not None else None
        else:
            usage_ns = counter(read(account / "cpuacct.usage").strip()) if account else None
        if cpu and cpu == v2:
            throttle = stats.get("throttled_usec")
            throttle_ns = throttle * 1000 if throttle is not None else None
        else:
            throttle_ns = stats.get("throttled_time")
        try:
            identity = (identifier, pid, (account or cpu).stat().st_ino)
        except OSError:
            return {"status": "unavailable", "reason": "cgroup_disappeared"}
        version = 1 if "cpu" in dirs or "cpuacct" in dirs else 2
        return {"status": "ok" if usage_ns is not None else "unavailable", "version": version,
                "identity": identity, "usage_ns": usage_ns, "throttle_ns": throttle_ns,
                "throttle_count": stats.get("nr_throttled"), "periods": stats.get("nr_periods"),
                "psi_us": psi_total(v2 / "cpu.pressure") if v2 and cpu == v2 else None}


def container_metrics(now, before, elapsed, vcpus):
    if not now.get("identity") or now.get("identity") != before.get("identity"):
        before = {}
    usage_ns = delta(now.get("usage_ns"), before.get("usage_ns"))
    return {"status": now["status"], "reason": now.get("reason"), "cgroup_version": now.get("version"),
            "cpu_cores": rate(usage_ns, elapsed, 1e-9),
            "host_capacity_pct": rate(usage_ns, elapsed * vcpus if elapsed and vcpus else None, 1e-7),
            "throttled_ms": rate(delta(now.get("throttle_ns"), before.get("throttle_ns")), 1e6),
            "throttled_periods": delta(now.get("throttle_count"), before.get("throttle_count")),
            "quota_periods": delta(now.get("periods"), before.get("periods")),
            "psi_some_pct": rate(delta(now.get("psi_us"), before.get("psi_us")), elapsed, 0.0001)}


def collect(args):
    proc = Path("/proc")
    if not (proc / "stat").is_file():
        raise SystemExit("Run cpu.py on the Linux host running the Docker daemon.")
    mounts = cgroup_mounts(proc)
    containers = {role: Container(getattr(args, role), proc, mounts) for role in ("backend", "mysql")}
    # Resolve metadata before the first measured interval. Subsequent samples use local kernel files.
    for container in containers.values():
        container.identify()
        container.retry_at = time.monotonic() + 5
    started = time.monotonic()
    end = started + args.duration
    target = started
    previous, previous_time = {}, None
    with args.output.open("x", encoding="utf-8", buffering=1) as stream:
        while True:
            time.sleep(max(0, target - time.monotonic()))
            now = time.monotonic()
            epoch_ms = time.time_ns() // 1_000_000
            elapsed = now - previous_time if previous_time is not None else None
            sample = {"host": host_sample(proc)}
            for role, container in containers.items():
                sample[role] = container.sample(now)
            row = {"ts_ms": epoch_ms, "interval_s": round(elapsed, 6) if elapsed else None,
                   "sampling_gap": elapsed > 1.5 * args.interval if elapsed else False,
                   "host": host_metrics(sample["host"], previous.get("host", {}), elapsed)}
            for role in containers:
                row[role] = container_metrics(sample[role], previous.get(role, {}), elapsed, row["host"]["online_vcpus"])
            stream.write(json.dumps(row, allow_nan=False) + "\n")
            previous, previous_time = sample, now
            if now >= end or target >= end:
                return
            # Skip expired deadlines instead of fabricating missed samples.
            next_tick = math.floor((time.monotonic() - started) / args.interval) + 1
            target = min(end, started + next_tick * args.interval)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--backend", required=True, help="Backend Docker container ID or name")
    parser.add_argument("--mysql", required=True, help="MySQL Docker container ID or name")
    parser.add_argument("--output", required=True, type=Path, help="New UTF-8 JSON Lines file")
    parser.add_argument("--duration", type=float, default=120, help="Observation duration in seconds")
    parser.add_argument("--interval", type=float, default=1, help="Target sampling interval in seconds")
    args = parser.parse_args()
    if not all(math.isfinite(v) and v > 0 for v in (args.duration, args.interval)):
        parser.error("duration and interval must be finite and positive")
    try:
        collect(args)
    except OSError as exc:
        sys.exit(str(exc))


if __name__ == "__main__":
    main()
