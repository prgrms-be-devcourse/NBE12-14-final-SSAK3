"""Compare zero and two background reports at matched room counts and a fixed shared pool size."""

import argparse
import json
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime
from pathlib import Path

from load_stack import BACKEND, configure_remote_write, load_environment, stop_process
from stt_mixed_load import (HERE, WINDOW_MS, barrier_server, fixture_command, mock_request,
                            now_ms, wait_until, write_json)
from stt_mixed_monitor import mixed_monitor


RESULTS = BACKEND / "build" / "reports" / "stt-pool-scale"
REPORT_START_MS = 8000
PROVIDER_DELAY_MS = 15000


def traffic(env, fixture, manifest, folder, monitor, experiment, variant, round_id, *, during_burst=None):
    rooms, audience = manifest["rooms"], manifest["audiencePerRoom"]
    with barrier_server(rooms, audience, grouped=True) as barrier:
        command = ["k6", "run", "--quiet", "--summary-export", str(folder / "k6-summary.json"),
                   "-e", f"FIXTURE_FILE={fixture.as_posix()}",
                   "-e", f"BASE_URL=http://127.0.0.1:{env['REPORT_LOAD_BACKEND_PORT']}",
                   "-e", f"CONTROL_URL=http://127.0.0.1:{barrier.server_port}",
                   "--tag", f"experiment={experiment}", "--tag", f"variant={variant}",
                   "--tag", f"round_id={round_id}"]
        k6_env = env.copy()
        if monitor is not None:
            configure_remote_write(command, k6_env)
            k6_env["K6_PROMETHEUS_RW_SERVER_URL"] = monitor.write_url
        command.append(str(HERE / "stt-mixed.js"))
        with (folder / "k6.log").open("wb") as log:
            process = subprocess.Popen(command, env=k6_env, stdout=log, stderr=subprocess.STDOUT)
            try:
                wait_until(lambda: barrier.ready == barrier.expected, process, 200,
                           f"{len(rooms)} hosts with {audience} audience connections each")
                start = now_ms() + 5000
                barrier.start_at = start
                barrier.released.set()
                print(f"{len(rooms)} rooms / {variant}: participants ready, measuring for 60s.", flush=True)
                triggered = None
                if variant == "B":
                    time.sleep(max(0, (start + REPORT_START_MS - now_ms()) / 1000))
                    triggered = now_ms()
                    if during_burst is None:
                        fixture_command("start-reports", fixture, env)
                    else:
                        during_burst()
                code = process.wait(timeout=max(0, (start + WINDOW_MS - now_ms()) / 1000) + 45)
            finally:
                stop_process(process)
        receipts = list(barrier.receipts.values())
        write_json(folder / "receipts.json", receipts)
    if code not in (0, 99):
        raise RuntimeError(f"k6 exited with {code}; see {folder / 'k6.log'}")
    return start, triggered, code, len(receipts)


def report_window(stats, db, expected, start, end):
    expected = {str(room["roomId"]) for room in expected}
    intervals = stats["intervals"]
    if stats["requests"] != len(expected) or set(intervals) != expected or not db["ok"]:
        return False
    if not expected:
        return True
    if any(len(intervals[rid]) != 1 for rid in expected):
        return False
    periods = [intervals[rid][0] for rid in expected]
    completed = db.get("completedAtMs", {})
    return (set(completed) == expected and all(start <= ts < end for ts in completed.values())
            and all(start <= p["startMs"] < (p["endMs"] or 0) < end for p in periods)
            and max(p["startMs"] for p in periods) < min(p["endMs"] for p in periods))


def measure(output, experiment, monitor, rooms, audience, round_id, variant, pool_size=10):
    folder = output / f"{round_id:02d}-{rooms}rooms-{variant}"
    folder.mkdir()
    settings = {"MAX_LIVE_ROOMS": str(rooms + 2), "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": str(pool_size),
                "REPORT_LOAD_STT_POOL_TIMING": "true"}
    with load_environment(
            folder, f"{experiment}-{round_id}-{variant.lower()}",
            background_reports=True, report_delay_ms=PROVIDER_DELAY_MS,
            backend_settings=settings) as env, tempfile.TemporaryDirectory() as private:
        fixture = Path(private).resolve() / "fixture.json"
        fixture_command("prepare", fixture, env, "--scale", "--rooms", str(rooms), "--audience", str(audience),
                        "--variant", variant, timeout=max(180, rooms * 6))
        manifest = json.loads(fixture.read_bytes())
        if len(manifest["rooms"]) != rooms or len(manifest["reportRooms"]) != (2 if variant == "B" else 0):
            raise RuntimeError("Prepared fixture does not match requested load")
        with monitor.observe(env, variant, round_id, require_histogram=True):
            start, triggered, code, receipt_count = traffic(
                env, fixture, manifest, folder, monitor, experiment, variant, round_id)
            end = start + WINDOW_MS
            verify_path = folder / "db-verification.json"
            db_code = fixture_command("verify", fixture, env, "--receipts", str(folder / "receipts.json"),
                                      "--output", str(verify_path), check=False, timeout=max(120, rooms * 3))
            db = json.loads(verify_path.read_bytes())
            stats = mock_request(env, "/stats")
            write_json(folder / "provider.json", {"triggeredAtMs": triggered, **stats})
            hikari = monitor.measure_window(variant, round_id, start, end)
            lifecycle = None
            if triggered and db["reports"].get("completedAtMs"):
                # DATETIME columns are precise to a second; include the entire last second.
                last = max(db["reports"]["completedAtMs"].values()) + 1000
                if last > triggered:
                    lifecycle = monitor.measure_lifecycle(variant, round_id, triggered, last)
        metrics = json.loads((folder / "k6-summary.json").read_bytes())["metrics"]
        def metric(name, field="count"):
            return metrics.get("stt_mixed_" + name, {}).get(field)
        window_ok = report_window(stats, db["reports"], manifest["reportRooms"], start, end)
        result = {"rooms": rooms, "audiencePerRoom": audience, "variant": variant, "round": round_id,
                  "startMs": start, "endMs": end, "reportsInWindow": window_ok,
                  "sttPlanned": rooms * 12, "sttSent": metric("save_attempts"), "sttAck": metric("save_success"),
                  "sttDbRows": sum(r["sttSegments"] for r in db["rooms"]),
                  "ackMissingInDb": sum(len(r["acknowledgedButMissingSttKeys"] or []) for r in db["rooms"]),
                  "dbWithoutAck": sum(len(r["storedWithoutAcknowledgement"] or []) for r in db["rooms"]),
                  "sttP95Ms": metric("save_ms", "p(95)"), "sttP99Ms": metric("save_ms", "p(99)"),
                  "sttAcquireP95Ms": metric("stt_acquire_ms", "p(95)"), "sttAcquireMaxMs": metric("stt_acquire_ms", "max"),
                  "sttAcquireSamples": metric("stt_acquire_ms"),
                  "sttScheduleLagP95Ms": metric("stt_dispatch_lag_ms", "p(95)"),
                  "plannedToAckP95Ms": metric("stt_scheduled_to_ack_ms", "p(95)"),
                  "burstSttP95Ms": metric("burst_ms", "p(95)"), "burstSamples": metric("burst_success"),
                  "voteP95Ms": metric("vote_ms", "p(95)"), "chatP95Ms": metric("chat_ms", "p(95)"),
                  "voteAcquireP95Ms": metric("vote_acquire_ms", "p(95)"), "voteAcquireSamples": metric("vote_acquire_ms"),
                  "votesSent": metric("vote_attempts"), "votesAck": metric("votes_success"),
                  "votesInWindow": metric("votes_in_window"), "chatSent": metric("chat_sent"),
                  "chatReceived": metric("chat_received"), "roomReceipts": receipt_count,
                  "k6ThresholdsPassed": code == 0, "dbChecksPassed": db_code == 0,
                  "reportLifecycleHikari": lifecycle, "hikari": hikari}
        result["matchedOfferedLoad"] = (result["sttSent"] == rooms * 12 and
            result["votesSent"] == rooms * min(40, audience) and result["chatSent"] == rooms * min(10, audience) * 6)
        result["measurementValid"] = (window_ok and receipt_count == rooms and result["matchedOfferedLoad"]
            and result["sttAcquireSamples"] == result["sttAck"] and result["sttAck"] > 0
            and result["voteAcquireSamples"] == result["votesAck"] and result["votesAck"] > 0
            and hikari["poolMax"] == pool_size and hikari["extendedCoverageSufficient"]
            and (variant == "A" or (lifecycle is not None and lifecycle["extendedCoverageSufficient"])))
        write_json(folder / "result.json", result)
        print(f"{rooms} rooms / {variant}: STT {result['sttAck']}/{result['sttPlanned']}, "
              f"p95 {result['sttP95Ms']} ms, checkout p95 {result['sttAcquireP95Ms']} ms, "
              f"pool peak {hikari['peakActive']}, pending {hikari['peakPending']}, votes {result['votesAck']}.", flush=True)
        return result


def run(levels, audience, repeats, order, pool_size=10):
    experiment = f"pool-{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:6]}"
    output = RESULTS / experiment
    output.mkdir(parents=True)
    print(f"Results: {output}", flush=True)
    with mixed_monitor(output, experiment) as monitor:
        report = {"experiment": experiment, "roomLevels": levels, "audiencePerRoom": audience,
                  "pool": pool_size, "remoteDelayMs": PROVIDER_DELAY_MS, "windowMs": WINDOW_MS,
                  "grafana": monitor.grafana_url, "runs": []}
        path = output / "comparison.json"
        write_json(path, report)
        pair = 0
        for rooms in levels:
            for _ in range(repeats):
                pair += 1
                comparable = True
                for variant in (order if pair % 2 else order[::-1]):
                    row = measure(output, experiment, monitor, rooms, audience, pair, variant, pool_size)
                    report["runs"].append(row)
                    write_json(path, report)
                    comparable = comparable and row["measurementValid"]
                if not comparable:
                    raise RuntimeError(f"Unmatched load or incomplete measurement at {rooms} rooms; inspect {path}")
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rooms", nargs="+", type=int, default=[6, 12, 24, 48])
    parser.add_argument("--audience", type=int, choices=range(1, 51), metavar="1..50", default=50)
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--pool-size", type=int, default=10, help="shared Hikari maximum pool size")
    parser.add_argument("--order", choices=["AB", "BA"], default="AB")
    args = parser.parse_args()
    if min(args.rooms + [args.repeats, args.pool_size]) < 1:
        parser.error("positive room counts, pool size and repeats required")
    try:
        run(args.rooms, args.audience, args.repeats, args.order, args.pool_size)
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
