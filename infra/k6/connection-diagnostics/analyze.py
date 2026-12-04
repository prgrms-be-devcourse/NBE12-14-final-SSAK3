"""Join observed JDBC leases to MySQL lock edges and overlapping CPU intervals."""

import argparse
from bisect import bisect_left, bisect_right
from collections import Counter, defaultdict
import csv
import json
import math
from pathlib import Path


def rows(folder, name):
    path = folder / (name + ".jsonl")
    if not path.exists():
        return
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            yield json.loads(line)


def write_csv(path, fields, records):
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(records)


def label(row):
    return " ".join(str(row.get(k, "unknown")) for k in ("source", "method", "route", "stage", "operation"))


def indexed_leases(leases):
    pools = defaultdict(list)
    for row in leases:
        if row["mysql_id"] >= 0 and row["outcome"] == "returned":
            pools[row["mysql_id"]].append(row)
    for cid, records in pools.items():
        records.sort(key=lambda r: r["acquired_ms"])
        pools[cid] = ([r["acquired_ms"] for r in records], records)
    return pools


def holding(index, connection_id, earliest, latest):
    if connection_id not in index:
        return None
    starts, records = index[connection_id]
    pos = bisect_left(starts, earliest) - 1
    # Hikari may give the physical session to its next borrower before close() returns.
    if pos < 0 or records[pos].get("close_start_ms", records[pos]["returned_ms"]) <= latest:
        return None
    if pos + 1 < len(records) and starts[pos + 1] <= latest:
        return None
    return records[pos]


def hold_overlap_ms(lease, start, end):
    """Closed leases only. Preserve sub-ms precision for complete in-window leases."""
    if lease["outcome"] != "returned":
        return 0
    acquired, returned = lease["acquired_ms"], lease["returned_ms"]
    if acquired < 0 or returned < acquired or acquired >= end or returned <= start:
        return 0
    duration = max(0, lease["held_us"] / 1000)
    if start <= acquired and returned <= end:
        return min(duration, end - start)
    return min(duration, min(returned, end) - max(acquired, start))


def lock_relation(waiter_status, blocker_status):
    if waiter_status == "WAITING" and blocker_status in ("WAITING", "GRANTED"):
        return "WAITING_TO_" + blocker_status
    return "OTHER_OR_UNKNOWN"


def interval_coverage(intervals, start, end):
    """Union of observed intervals. Tolerate 2 ms of wall/monotonic timestamp rounding."""
    cursor = start
    gap_count = 0
    uncovered = largest_gap = 0
    for left, right in intervals:
        if left >= end:
            break
        if right <= start or right <= left:
            continue
        left, right = max(start, left), min(end, right)
        gap = left - cursor
        if gap > 2:
            gap_count += 1
            largest_gap = max(largest_gap, gap)
            uncovered += gap
        cursor = max(cursor, right)
    tail = end - cursor
    if tail > 2:
        gap_count += 1
        largest_gap = max(largest_gap, tail)
        uncovered += tail
    return {"complete": gap_count == 0, "coveredMs": round(end - start - uncovered, 2),
            "uncoveredMs": round(uncovered, 2), "gapCount": gap_count, "largestGapMs": round(largest_gap, 2)}


def stream_coverage(pool_times, lock_times, cpu, lock_interval_ms, start, end):
    # Gauges and locks are point samples. A pair at the expected cadence brackets
    # the interval between reads. Neither gauge nor lock visibility is continuous.
    coverage = {}
    for name, times, cadence in (("pool", pool_times, 1000), ("locks", lock_times, lock_interval_ms)):
        spans = ((a, b) for a, b in zip(times, times[1:]) if 0 < b - a <= 1.5 * cadence)
        coverage[name] = interval_coverage(spans, start, end)
        coverage[name]["maxAcceptedSampleGapMs"] = 1.5 * cadence
    for section, field in (("host", "executing_pct"), ("backend", "cpu_cores"), ("mysql", "cpu_cores")):
        spans = ((r["ts_ms"] - 1000 * r["interval_s"], r["ts_ms"]) for r in cpu
                 if not r["sampling_gap"] and r[section].get(field) is not None)
        coverage[section + "Cpu"] = interval_coverage(spans, start, end)
    return coverage


def analyze(folder, result):
    meta = json.loads((folder / "capture.json").read_text(encoding="utf-8"))
    start, end = meta["startMs"], meta["endMs"]
    if result is not None:
        if meta["runId"] != result["runId"] or not result.get("startEpochMs"):
            raise ValueError("run ID mismatch or missing measurement startEpochMs")
        start = result["startEpochMs"]
        end = start + 60_000
    def window(t):
        return start <= t <= end
    leases = []
    for r in rows(folder, "leases"):
        # Keep errors, acquisition-only waits, and holders crossing a window boundary.
        finish = r["returned_ms"] if r["returned_ms"] >= 0 else (
            r["acquire_start_ms"] + (r["acquire_us"] + max(0, r["held_us"])) / 1000)
        if finish >= start and r["acquire_start_ms"] <= end:
            r.update(lease=len(leases) + 1, request=label(r), hold_overlap_ms=hold_overlap_ms(r, start, end),
                     waiter_edge_observations=0, granted_blocker_edges=0, waiting_blocker_edges=0, other_blocker_edges=0,
                     acquire_offset_ms=r["acquire_start_ms"] - start)
            leases.append(r)
    index = indexed_leases(leases)
    cpu = sorted((r for r in rows(folder, "cpu") if r["interval_s"]),
                 key=lambda r: r["ts_ms"])
    ticks = [r["ts_ms"] for r in cpu]
    cpu_fields = {"host_executing_pct": ("host", "executing_pct"), "host_psi_some_pct": ("host", "psi_some_pct"),
                  "backend_cores": ("backend", "cpu_cores"), "mysql_cores": ("mysql", "cpu_cores"),
                  "backend_throttled_ms": ("backend", "throttled_ms"),
                  "mysql_throttled_ms": ("mysql", "throttled_ms")}
    for r in leases:
        inside = []
        if r["outcome"] == "returned":
            for i in range(bisect_right(ticks, r["acquired_ms"]), len(cpu)):
                c = cpu[i]
                if c["ts_ms"] - c["interval_s"] * 1000 >= r["returned_ms"]:
                    break
                if not c["sampling_gap"]:
                    inside.append(c)
        for name, (section, key) in cpu_fields.items():
            values = [c[section][key] for c in inside if c[section].get(key) is not None]
            r[name] = max(values, default=None)

    edges = []
    lock_times = []
    lock_samples = skipped = truncated = max_clock_gap = 0
    for s in rows(folder, "locks"):
        if s["kind"] != "sample":
            continue
        lock_times.append(s["atMs"])
        if not window(s["atMs"]):
            continue
        lock_samples += 1
        skipped += s["skippedIntervals"]
        truncated += int(s["truncated"])
        # Use the whole read interval. IDs can be reused immediately after return.
        earliest = min(s["atMs"], s["hostStartedAtMs"])
        latest = max(s["mysqlCompletedAtMs"], s["hostStartedAtMs"] + math.ceil(s["queryElapsedMs"]))
        max_clock_gap = max(max_clock_gap, abs(s["atMs"] - s["hostStartedAtMs"]))
        for e in s["edges"]:
            relation = lock_relation(e["waiter"]["lockStatus"], e["blocker"]["lockStatus"])
            row = {"at_ms": s["atMs"], "offset_ms": s["atMs"] - start, "relation": relation}
            for role in ("waiter", "blocker"):
                side = e[role]
                owner = holding(index, side["connectionId"], earliest, latest)
                if owner:
                    if role == "waiter":
                        owner["waiter_edge_observations"] += 1
                    else:
                        field = {"WAITING_TO_GRANTED": "granted_blocker_edges",
                                 "WAITING_TO_WAITING": "waiting_blocker_edges"}.get(relation, "other_blocker_edges")
                        owner[field] += 1
                statement = side.get("lockStatement") or {}
                row.update({role + "_lease": owner["lease"] if owner else None,
                            role + "_request": owner["request"] if owner else None,
                            role + "_match_bound": ("close_start" if "close_start_ms" in owner else "legacy_return") if owner else None,
                            role + "_mysql": side["connectionId"], role + "_table": side["tableName"],
                            role + "_index": side["indexName"], role + "_mode": side["lockMode"],
                            role + "_status": side["lockStatus"],
                            role + "_stmt": statement.get("operation"), role + "_digest": statement.get("digest")})
            edges.append(row)
    groups = defaultdict(list)
    for r in leases:
        groups[r["request"]].append(r)
    grouped = []
    for request, records in groups.items():
        holds = [r["hold_overlap_ms"] for r in records if r["hold_overlap_ms"] > 0]
        grouped.append(dict(request=request, captured=len(records), total_hold_overlap_ms=round(sum(holds), 2),
                            max_hold_overlap_ms=max(holds, default=None), max_acquire_ms=max(r["acquire_us"] for r in records)/1000,
                            observed_waiter_leases=sum(r["waiter_edge_observations"] > 0 for r in records),
                            observed_granted_blocker_leases=sum(r["granted_blocker_edges"] > 0 for r in records),
                            observed_waiting_blocker_leases=sum(r["waiting_blocker_edges"] > 0 for r in records)))
    grouped.sort(key=lambda g: -g["total_hold_overlap_ms"])

    samples = [s for s in rows(folder, "pool") if "series" in s]
    def counter(name, sample):
        return next((p["value"] for p in sample["series"] if p["name"] == name), None)
    def increase(name):
        if len(samples) < 2:
            return None
        first, last = counter(name, samples[0]), counter(name, samples[-1])
        return last - first if first is not None and last is not None and last >= first else None

    cpu_window = [r for r in cpu if window(r["ts_ms"])]
    lock_times.sort()
    pool_times = sorted(s["atMs"] for s in samples if {"hikaricp_connections_active", "hikaricp_connections_pending"}
                        <= {p["name"] for p in s["series"] if math.isfinite(p["value"])})
    lock_interval_ms = meta["lockIntervalS"] * 1000
    missing = [n for n in ("cpu", "leases", "locks", "pool") if not (folder / (n + ".jsonl")).is_file()]
    def coverage_for(lo, hi):
        return stream_coverage(pool_times, lock_times, cpu, lock_interval_ms, lo, hi)

    def fully_covered(coverage, lo, hi):
        return (meta["complete"] and not missing and meta["startMs"] <= lo and meta["endMs"] >= hi
                and all(s["complete"] for s in coverage.values()))

    coverage = coverage_for(start, end)
    stats = {"runId": meta["runId"], "captureComplete": meta["complete"],
             "missingFiles": missing,
             "windowStartMs": start, "windowEndMs": end,
             "metadataBracketsWindow": meta["startMs"] <= start and meta["endMs"] >= end,
             "sampledStreamCoverage": coverage, "captureCoversWindow": fully_covered(coverage, start, end),
             "poolSamplesInWindow": sum(window(s["atMs"]) for s in samples),
             "capturePoolErrors": meta["poolErrors"], "captureInvalidLeaseLines": meta["invalidLeaseLines"],
             "captureParsedLeaseLines": meta["leaseLines"],
             "captureEmittedCounterDelta": increase("react_db_lease_diagnostics_emitted_total"),
             "captureDroppedCounterDelta": increase("react_db_lease_diagnostics_dropped_total"),
             "capturedLeaseRecordsInWindow": len(leases), "outcomes": dict(Counter(r["outcome"] for r in leases)),
             "leasesWithThreadCpu": sum(r["held_cpu_us"] >= 0 for r in leases),
             "leasesWithThreadRunqueue": sum(r.get("held_runqueue_us", -1) >= 0 for r in leases),
             "lockSamples": lock_samples, "lockEdgeObservations": len(edges), "lockSkippedIntervals": skipped,
             "lockEdgeObservationsByRelation": dict(Counter(e["relation"] for e in edges)),
             "lockTruncatedSamples": truncated, "maxDbHostSampleStartDifferenceMs": max_clock_gap,
             "cpuSamples": len(cpu_window), "cpuSamplingGaps": sum(r["sampling_gap"] for r in cpu_window),
             "usableCpuIntervals": {k: sum(not r["sampling_gap"] and r[k].get(f) is not None for r in cpu_window)
                                    for k, f in (("host", "executing_pct"), ("mysql", "cpu_cores"), ("backend", "cpu_cores"))},
             "elapsedHoldRankingOfCapturedLeases": grouped}
    if result is not None:
        lo, hi = start - 300_000, end + 120_000
        monitoring = coverage_for(lo, hi)
        stats["monitoringStreamCoverage"] = monitoring
        stats["coversRequestedMonitoringWindow"] = fully_covered(monitoring, lo, hi)
        rounds = []
        for offset in (15_000, 40_000):
            lo, hi = start + offset, start + offset + 10_000
            returned = [r for r in leases if r["outcome"] == "returned" and lo <= r["returned_ms"] < hi]
            overlapping = [(overlap, r) for r in leases if (overlap := hold_overlap_ms(r, lo, hi)) > 0]
            longest_ms, longest = max(overlapping, key=lambda pair: pair[0], default=(None, None))
            relations = Counter(e["relation"] for e in edges if lo <= e["at_ms"] < hi)
            pending = [p["value"] for s in samples if lo <= s["atMs"] < hi for p in s["series"]
                       if p["name"] == "hikaricp_connections_pending"]
            rounds.append({"startOffsetMs": offset, "durationMs": hi - lo, "maxObservedPending": max(pending, default=None),
                           "sampledStreamCoverage": coverage_for(lo, hi),
                           "lockEdgeObservations": sum(relations.values()), "lockEdgeObservationsByRelation": dict(relations),
                           "capturedReturns": len(returned), "longestCapturedLease": longest and longest["lease"],
                           "capturedOverlappingHolds": len(overlapping), "longestCapturedHoldOverlapMs": longest_ms,
                           "longestCapturedRequest": longest and longest["request"]})
        stats["voteWindows"] = rounds
    write_csv(folder / "lease-evidence.csv",
              ["lease", "request", "outcome", "mysql_id", "acquire_offset_ms", "acquire_start_ms", "acquired_ms", "close_start_ms", "returned_ms",
               "acquire_us", "held_us", "hold_overlap_ms", "held_cpu_us", "held_runqueue_us", "waiter_edge_observations",
               "granted_blocker_edges", "waiting_blocker_edges", "other_blocker_edges", *cpu_fields], leases)
    write_csv(folder / "lock-pairs.csv", ["at_ms", "offset_ms", "relation"] + [r + "_" + k for r in ("waiter", "blocker")
              for k in ("lease", "request", "match_bound", "mysql", "table", "index", "mode", "status", "stmt", "digest")], edges)
    (folder / "summary.json").write_text(json.dumps(stats, indent=2, ensure_ascii=False), encoding="utf-8")
    return stats


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--result", type=Path, help="production-runner result.json to select its 60s window")
    args = parser.parse_args()
    result = json.loads(args.result.read_text(encoding="utf-8")) if args.result else None
    output = analyze(args.folder, result)
    print(f"Saved summary.json, lease-evidence.csv and lock-pairs.csv to {args.folder}")
    print(f"Captured {output['capturedLeaseRecordsInWindow']} lease records, "
          f"{output['lockSamples']} lock samples, {output['lockEdgeObservations']} edge observations")
