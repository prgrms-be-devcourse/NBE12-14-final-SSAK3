"""Collect one bounded run on the EC2 Docker host. Uses only the standard library."""

import argparse
from contextlib import ExitStack
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import threading
import time
from urllib.request import urlopen


HERE = Path(__file__).resolve().parent
METRICS = {
    "react_db_lease_diagnostics_enabled", "react_db_lease_diagnostics_dropped_total",
    "react_db_lease_diagnostics_emitted_total", "hikaricp_connections_active",
    "hikaricp_connections_idle", "hikaricp_connections_pending", "hikaricp_connections_max",
    "hikaricp_connections_acquire_seconds_max", "hikaricp_connections_usage_seconds_max",
    "hikaricp_connections_acquire_seconds_sum", "hikaricp_connections_acquire_seconds_count",
    "hikaricp_connections_usage_seconds_sum", "hikaricp_connections_usage_seconds_count",
    "hikaricp_connections_timeout_total",
}
ENDPOINT = "http://127.0.0.1:18080/actuator/prometheus"
NUMBER_FIELDS = {"acquire_start_ms", "acquired_ms", "returned_ms", "acquire_us",
                 "held_us", "held_cpu_us", "mysql_id", "dropped_total"}
TEXT_FIELDS = {"source", "method", "route", "operation", "stage", "outcome"}


def now_ms():
    return time.time_ns() // 1_000_000


def write_row(stream, row):
    print(json.dumps(row, separators=(",", ":")), file=stream)


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=10).strip()


def service(project, name):
    ids = docker("ps", "--no-trunc", "--filter", "label=com.docker.compose.project=" + project,
                 "--filter", "label=com.docker.compose.service=" + name, "--format", "{{.ID}}").splitlines()
    if len(ids) != 1:
        raise RuntimeError(f"{project}/{name}: expected one running container, found {len(ids)}")
    return ids[0]


def identity(container):
    return docker("inspect", "-f", "{{.Id}} {{.Image}} {{.State.StartedAt}}", container)


def pool_sample(url):
    # Spring Boot accepts repeated metric family names as a comma-delimited includedNames.
    families = sorted({re.sub(r"_(?:total|sum|count)$", "", n) for n in METRICS} | METRICS)
    with urlopen(url + "?includedNames=" + ",".join(families), timeout=3) as resp:
        lines = resp.read().decode("utf-8").splitlines()
    series = []
    for line in lines:
        if not line or line.startswith("#"):
            continue
        key = re.split(r"[{ ]", line, maxsplit=1)[0]
        if key not in METRICS:
            continue
        labels = re.search(r'\bpool="([\w.-]+)"', line)
        series.append({"name": key, "pool": labels[1] if labels else None,
                       "value": float(line.split()[-1])})
    if not any(s["name"] == "react_db_lease_diagnostics_enabled" and s["value"] == 1 for s in series):
        raise RuntimeError("missing enabled diagnostics gauge; verify backend image, env and Actuator URL")
    if not any(s["name"] == "hikaricp_connections_active" for s in series):
        raise RuntimeError("missing Hikari active gauge; verify pool metrics")
    return {"atMs": now_ms(), "series": series}


def lease_from_log(line):
    prefix, sep, message = line.partition(" : ")
    if (not sep or not prefix.rstrip().endswith(".DatabaseLeaseDiagnostics")
            or not message.startswith("REACT_DB_LEASE ")):
        return None
    row = {}
    for field in message.split()[1:]:
        key, sep, val = field.partition("=")
        if sep and (key in NUMBER_FIELDS or key in {"held_runqueue_us", "close_start_ms"}) and re.fullmatch(r"-?\d+", val):
            row[key] = int(val)
        elif sep and key in TEXT_FIELDS and re.fullmatch(r"[\w./:{}*#$-]{1,240}", val):
            row[key] = val
    if NUMBER_FIELDS <= row.keys() and {"outcome", "operation", "source"} <= row.keys():
        return row
    return None


def save_leases(pipe, path, stats):
    # Never write unfiltered application logs to the result directory.
    with pipe, path.open("x", buffering=1, encoding="utf-8") as stream:
        for line in pipe:
            if " REACT_DB_LEASE " in line:
                row = lease_from_log(line)
                if row is None:
                    stats["invalidLeaseLines"] += 1
                else:
                    write_row(stream, row)
                    stats["leaseLines"] += 1


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def collectors_ready(folder):
    # Only called during startup. A capabilities header or a CPU baseline alone
    # does not prove that the observer can read actual lock and CPU samples.
    for name in ("locks", "cpu"):
        path = folder / (name + ".jsonl")
        if not path.exists():
            return False
        valid = False
        with path.open(encoding="utf-8") as stream:
            for line in stream:
                if not line.endswith("\n"):
                    break
                row = json.loads(line)
                if name == "locks":
                    valid = row.get("kind") == "sample"
                else:
                    valid = all(row[k].get(field) is not None for k, field in (
                        ("host", "executing_pct"), ("mysql", "cpu_cores"), ("backend", "cpu_cores")))
                if valid:
                    break
        if not valid:
            return False
    return True


def capture(args, folder, meta):
    backend = args.backend_container or service(args.project, "backend")
    mysql = args.mysql_container or service(args.project, "mysql")
    meta["backend"], meta["mysql"] = identity(backend), identity(mysql)
    initial = pool_sample(args.metrics_url)
    since = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    begin = time.monotonic()
    ready = False
    with ExitStack() as stack:
        logs = subprocess.Popen(["docker", "logs", "--follow", "--since", since, backend],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                encoding="utf-8", errors="replace")
        thread = threading.Thread(target=save_leases, args=(logs.stdout, folder / "leases.jsonl", meta))
        thread.start()
        stack.callback(thread.join)
        stack.callback(stop, logs)
        workers = {}
        for name, script, params in [
            ("cpu", "cpu.py", ["--backend", backend, "--mysql", mysql, "--interval", "1"]),
            ("locks", "mysql_locks.py", ["--container", mysql, "--interval", str(args.lock_interval)]
             + (["--defaults-extra-file", args.mysql_defaults_file] if args.mysql_defaults_file else [])),
        ]:
            proc = subprocess.Popen([sys.executable, str(HERE / script), *params, "--duration",
                                     str(args.duration), "--output", str(folder / (name + ".jsonl"))])
            stack.callback(stop, proc)
            workers[name] = proc
        with (folder / "pool.jsonl").open("x", buffering=1, encoding="utf-8") as pool:
            write_row(pool, initial)
            while time.monotonic() - begin < args.duration:
                if logs.poll() is not None or not thread.is_alive():
                    raise RuntimeError("backend log stream ended early")
                for name, proc in workers.items():
                    if proc.poll() is not None and (proc.returncode or time.monotonic() - begin < args.duration - 1):
                        raise RuntimeError(f"{name} collector ended early (exit {proc.returncode})")
                if not ready and collectors_ready(folder):
                    ready = True
                    print(f"READY {args.run_id} {folder}", flush=True)
                if not ready and time.monotonic() - begin > 15:
                    raise RuntimeError("no valid MySQL and CPU samples; check locks.jsonl and cpu.jsonl on the Docker host")
                next_tick = min(begin + args.duration, begin + int(time.monotonic() - begin) + 1)
                time.sleep(max(0, next_tick - time.monotonic()))
                try:
                    write_row(pool, pool_sample(args.metrics_url))
                except (OSError, ValueError, RuntimeError) as exc:
                    meta["poolErrors"] += 1
                    write_row(pool, {"atMs": now_ms(), "error": type(exc).__name__})
        for name, proc in workers.items():
            if proc.wait(timeout=15):
                raise RuntimeError(f"{name} collector failed")
        if not ready or identity(backend) != meta["backend"] or identity(mysql) != meta["mysql"]:
            raise RuntimeError("missing collector output or container restarted during capture")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--project", default="react-app")
    parser.add_argument("--backend-container", help="override Compose backend discovery")
    parser.add_argument("--mysql-container", help="override Compose mysql discovery")
    parser.add_argument("--output-root", type=Path, default=Path("load-results"))
    parser.add_argument("--duration", type=int, default=540)
    parser.add_argument("--lock-interval", type=float, default=0.25)
    parser.add_argument("--metrics-url", default=ENDPOINT)
    parser.add_argument("--mysql-defaults-file", help="existing mysql client options file inside MySQL container")
    args = parser.parse_args()
    if not re.fullmatch("[A-Za-z0-9][A-Za-z0-9_-]{0,79}", args.run_id):
        parser.error("invalid run ID")
    if not 3 <= args.duration <= 3600 or not 0.1 <= args.lock_interval <= 10:
        parser.error("duration must be 3..3600s and lock interval 0.1..10s")
    os.umask(0o077)
    folder = args.output_root / args.run_id / "diagnostics"
    folder.mkdir(parents=True, exist_ok=False)
    meta = {"runId": args.run_id, "startMs": now_ms(), "durationS": args.duration,
            "lockIntervalS": args.lock_interval, "complete": False, "invalidLeaseLines": 0,
            "leaseLines": 0, "poolErrors": 0}
    def interrupt(signum, frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, interrupt)
    try:
        capture(args, folder, meta)
        meta["complete"] = True
    finally:
        meta["endMs"] = now_ms()
        (folder / "capture.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    print(f"Saved {folder}", flush=True)


if __name__ == "__main__":
    main()
