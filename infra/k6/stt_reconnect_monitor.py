"""Sample the instrumented loopback backend and its disposable MySQL around one k6 run."""

import json
import math
import re
import time
from contextlib import contextmanager
from datetime import datetime
from http.client import HTTPConnection, HTTPException
from threading import Event, Thread

from report_fixture import query


METRICS = {
    "hikaricp_connections_active", "hikaricp_connections_max", "hikaricp_connections_pending",
    "hikaricp_connections_acquire_seconds_count", "hikaricp_connections_acquire_seconds_sum",
    "hikaricp_connections_usage_seconds_count", "hikaricp_connections_usage_seconds_sum",
    "hikaricp_connections_timeout_total", "process_cpu_usage", "system_cpu_usage",
    "jvm_gc_pause_seconds_count", "jvm_gc_pause_seconds_sum",
    "react_ai_scheduler_live_duration_seconds_count", "react_ai_scheduler_live_duration_seconds_sum",
}


def epoch_ms():
    return time.time_ns() // 1_000_000


def scrape(port):
    sample = {"startMs": epoch_ms()}
    connection = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", "/actuator/prometheus")
        response = connection.getresponse()
        if response.status != 200:
            raise RuntimeError(f"Actuator returned HTTP {response.status}")
        values = {}
        for line in response.read().decode().splitlines():
            if not line.startswith(("hikaricp_", "process_cpu_", "system_cpu_", "jvm_gc_pause_", "react_ai_scheduler_live_")):
                continue
            name = re.split(r"[{ ]", line, maxsplit=1)[0]
            if name in METRICS:
                value = float(line.rsplit(" ", 1)[1])
                if math.isfinite(value):
                    # GC counters are labelled by cause/action. This launcher has one Hikari pool.
                    values[name] = values.get(name, 0) + value
        if "hikaricp_connections_pending" not in values:
            raise RuntimeError("Hikari scrape missing pending gauge")
        sample["values"] = values
    except (OSError, HTTPException, RuntimeError, ValueError) as error:
        sample["error"] = type(error).__name__
    finally:
        connection.close()
        sample["endMs"] = epoch_ms()
    return sample


def mysql_snapshot(container):
    # No query parameters, account identifiers, or raw SQL payloads are retained. MySQL
    # digest text contains normalized statements. Server timer units are picoseconds.
    rows = query("""
        SELECT JSON_ARRAY('status', VARIABLE_NAME, CAST(VARIABLE_VALUE AS UNSIGNED))
          FROM performance_schema.global_status
         WHERE UPPER(VARIABLE_NAME) IN ('INNODB_LOG_WAITS',
             'INNODB_BUFFER_POOL_WAIT_FREE', 'INNODB_ROW_LOCK_TIME', 'INNODB_ROW_LOCK_WAITS');
        SELECT JSON_ARRAY('status', NAME, COUNT) FROM information_schema.INNODB_METRICS
         WHERE NAME = 'lock_deadlocks' AND STATUS = 'enabled';
        SELECT JSON_ARRAY('statement', DIGEST, DIGEST_TEXT, COUNT_STAR,
                          SUM_TIMER_WAIT, MAX_TIMER_WAIT)
          FROM performance_schema.events_statements_summary_by_digest
         WHERE SCHEMA_NAME = 'report_load'
           AND (REGEXP_LIKE(DIGEST_TEXT, 'STT_SEGMENTS|STT_SESSIONS|STT_GAPS|LECTURE_ROOMS|AI_ANALYSES|CHAT_MESSAGES|USERS', 'i')
                OR DIGEST_TEXT IN ('COMMIT', 'ROLLBACK'));
        SELECT JSON_ARRAY('file', EVENT_NAME, COUNT_STAR, SUM_TIMER_WAIT, MAX_TIMER_WAIT)
          FROM performance_schema.file_summary_by_event_name
         WHERE EVENT_NAME LIKE 'wait/io/file/innodb/%' OR EVENT_NAME LIKE 'wait/io/file/sql/binlog%';
    """, container=container)
    result = {"status": {}, "statement": {}, "file": {}}
    for row in rows:
        kind, key, *fields = json.loads(row)
        result[kind][key] = fields
    if not result["status"] or not result["statement"]:
        raise RuntimeError("MySQL diagnostic counters or statement digests unavailable")
    return result


def mysql_delta(before, after):
    result = {"statusDelta": {key: val[0] - before["status"][key][0] for key, val in after["status"].items()},
              "statements": [], "fileIo": []}
    for kind, name in (("statement", "statements"), ("file", "fileIo")):
        for key, values in after[kind].items():
            count, total, maximum = values[-3:]
            old_count, old_total, old_max = before[kind].get(key, [0, 0, 0])[-3:]
            if count <= old_count:
                continue
            row = {"key": key, "count": count - old_count, "sumMs": (total - old_total) / 1e9,
                   "lifetimeMaxMs": maximum / 1e9,
                   "intervalMaxMs": maximum / 1e9 if maximum > old_max or not old_count else None}
            if kind == "statement":
                row["digestText"] = values[0]
            result[name].append(row)
        result[name].sort(key=lambda row: row["sumMs"], reverse=True)
    return result


@contextmanager
def observe_backend(env, output):
    container = env["REPORT_LOAD_MYSQL_CONTAINER"]
    if not re.fullmatch(r"react-report-load-mysql-[A-Za-z0-9_.-]+", container):
        raise ValueError("Expected a disposable load-test MySQL container")
    port = int(env["REPORT_LOAD_MONITOR_PORT"])
    before = mysql_snapshot(container)
    samples = [scrape(port)]
    if "error" in samples[0]:
        raise RuntimeError("Cannot sample the test backend's Hikari metrics")
    stop = Event()

    def poll():
        while not stop.wait(0.5):
            samples.append(scrape(port))

    worker = Thread(target=poll, daemon=True)
    worker.start()
    try:
        yield
    finally:
        stop.set()
        worker.join()
        samples.append(scrape(port))
        result = {"samples": samples, "mysql": mysql_delta(before, mysql_snapshot(container))}
        (output / "backend-diagnostics.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


def log_window(path, begin_ms, end_ms):
    # Unified JVM logging timestamps correspond to the end of the pause. Count only the
    # overlapping milliseconds if an event crosses the boundary. GC and safepoints overlap.
    summary = {"gc": [], "safepoint": []}
    rejection_offsets = []
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        stamp = re.match(r"^\[?(\d{4}-\d\d-\d\dT[0-9:.]+(?:Z|[+-]\d\d:?\d\d))", line)
        if not stamp:
            continue
        value = re.sub(r"([+-]\d\d)(\d\d)$", r"\1:\2", stamp[1]).replace("Z", "+00:00")
        at = round(datetime.fromisoformat(value).timestamp() * 1000)
        if "AudienceAnalysisScheduler" in line and "TaskRejectedException" in line and begin_ms <= at <= end_ms:
            rejection_offsets.append(at - begin_ms)
        if not line.startswith("[") or at < begin_ms:
            continue
        safepoint = re.search(r'\[safepoint *\].*\bTotal:\s*(\d+) ns', line)
        gc = re.search(r'\[gc *\].*\bPause\b.*\s(\d+(?:\.\d+)?)ms\s*$', line)
        if safepoint:
            kind, duration = "safepoint", int(safepoint[1]) / 1e6
        elif gc:
            kind, duration = "gc", float(gc[1])
        else:
            continue
        # Subtract relative times to preserve precision of millisecond fractions.
        offset = at - begin_ms
        overlap = min(end_ms - begin_ms, offset) - max(0, offset - duration)
        if overlap > 0:
            summary[kind].append(overlap)
    return {**{kind: {"count": len(times), "sumOverlapMs": round(sum(times), 3),
                      "maxOverlapMs": round(max(times, default=0), 3)} for kind, times in summary.items()},
            "aiRejectedWarnings": len(rejection_offsets),
            "aiFirstRejectionOffsetMs": min(rejection_offsets, default=None),
            "aiLastRejectionOffsetMs": max(rejection_offsets, default=None)}


def summarize_backend(folder, begin_ms, end_ms):
    if end_ms <= begin_ms:
        raise ValueError("Invalid reconnect measurement interval")
    data = json.loads((folder / "backend-diagnostics.json").read_text(encoding="utf-8"))
    configured_sizes = {s["values"].get("hikaricp_connections_max")
                        for s in data["samples"] if "values" in s}
    if len(configured_sizes) != 1 or None in configured_sizes:
        raise ValueError("Expected a stable Hikari maximum on every successful scrape")
    overlapping = [s for s in data["samples"] if s["startMs"] <= end_ms and s["endMs"] >= begin_ms]
    inside = [s for s in overlapping if "values" in s and begin_ms <= s["startMs"] and s["endMs"] <= end_ms]

    def values(key):
        return [s["values"][key] for s in inside if key in s["values"]]

    def delta(key):
        points = values(key)
        return points[-1] - points[0] if len(points) == len(inside) and len(points) >= 2 else None

    def timer(prefix):
        count, seconds = delta(prefix + "_count"), delta(prefix + "_sum")
        return {"count": count, "meanMs": round(seconds * 1000 / count, 3) if count and seconds is not None else None}

    ticks = [begin_ms, *(s["endMs"] for s in inside), end_ms]
    mysql = data["mysql"]

    def maxima(rows):
        return {"maxObservedIntervalMs": max((r["intervalMaxMs"] for r in rows if r["intervalMaxMs"] is not None),
                                             default=None),
                "maxLifetimeUpperBoundMs": max((r["lifetimeMaxMs"] for r in rows), default=None)}

    return {"startMs": begin_ms, "endMs": end_ms, "observedPoolMaximum": int(configured_sizes.pop()),
            "wholeScrapes": len(inside),
            "firstToLastScrapeMs": inside[-1]["endMs"] - inside[0]["endMs"] if len(inside) >= 2 else None,
            "maxGapBetweenScrapesIncludingEdgesMs": max(b - a for a, b in zip(ticks, ticks[1:])),
            "maxOverlappingScrapeDurationMs": max((s["endMs"] - s["startMs"] for s in overlapping), default=None),
            "overlappingScrapeErrors": sum("error" in s for s in overlapping),
            "peakPoolActive": max(values("hikaricp_connections_active"), default=None),
            "peakPoolPending": max(values("hikaricp_connections_pending"), default=None),
            "partialWindowPoolUsage": timer("hikaricp_connections_usage_seconds"),
            "partialWindowPoolAcquire": timer("hikaricp_connections_acquire_seconds"),
            "partialWindowAiExecution": timer("react_ai_scheduler_live_duration_seconds"),
            "peakProcessCpuRatio": max(values("process_cpu_usage"), default=None),
            "peakSystemCpuRatio": max(values("system_cpu_usage"), default=None),
            "log": log_window(folder / "backend.log", begin_ms, end_ms),
            "wholeK6Mysql": {"statusDelta": mysql["statusDelta"],
                             "selectedStatementTimers": maxima(mysql["statements"]),
                             "innodbAndBinlogFileTimers": maxima(mysql["fileIo"])}}
