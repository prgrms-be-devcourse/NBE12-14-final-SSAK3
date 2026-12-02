"""Compare STT latency with zero or two synchronous reports on a disposable local stack."""

import argparse
import json
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from contextlib import closing, contextmanager
from datetime import datetime
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from load_stack import BACKEND, configure_remote_write, load_environment, stop_process
from stt_mixed_monitor import mixed_monitor


HERE = Path(__file__).resolve().parent
RESULTS = BACKEND / "build" / "reports" / "stt-mixed"
WINDOW_MS = 60_000


def now_ms():
    return time.time_ns() // 1_000_000


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")


class StartBarrier(ThreadingHTTPServer):
    """Give all connected k6 actors a single future start time on the generator clock."""
    request_queue_size = 512

    def __init__(self, rooms, audience, *, grouped=False):
        super().__init__(("127.0.0.1", 0), BarrierHandler)
        self.expected = {(room["roomId"], "audience", i) for room in rooms for i in range(0 if grouped else audience)}
        self.expected.update((room["roomId"], "host", 0) for room in rooms)
        self.receipts = {}
        self.ready = set()
        self.lock = threading.Lock()
        self.start_at = 0
        self.released = threading.Event()


class BarrierHandler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, data):
        body = json.dumps(data).encode("ascii")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path == "/receipts":
            try:
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= 256 * 1024:
                    raise ValueError("Invalid receipt size")
                receipt = json.loads(self.rfile.read(size))
                room = receipt["roomId"]
                if (room, "host", 0) not in self.server.expected or not isinstance(receipt["sttKeys"], list):
                    raise ValueError("Unknown receipt")
                with self.server.lock:
                    if room in self.server.receipts:
                        return self.reply(409, {})
                    self.server.receipts[room] = receipt
            except (KeyError, TypeError, ValueError):
                return self.reply(400, {})
            return self.reply(200, {"saved": True})
        if self.path != "/ready":
            return self.reply(404, {})
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size < 1024:
                raise ValueError("Invalid payload length")
            actor = json.loads(self.rfile.read(size))
            key = (actor["roomId"], actor["role"], actor["index"])
            if key not in self.server.expected:
                raise ValueError("Unknown actor")
        except (ValueError, TypeError, KeyError):
            return self.reply(400, {})
        with self.server.lock:
            self.server.ready.add(key)
        self.reply(200, {"ready": True})

    def do_GET(self):
        if self.path != "/clock":
            return self.reply(404, {})
        self.server.released.wait(timeout=1.0)
        self.reply(200, {"startAt": self.server.start_at})


@contextmanager
def barrier_server(rooms, audience, *, grouped=False):
    with StartBarrier(rooms, audience, grouped=grouped) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.released.set()
            server.shutdown()
            thread.join()


def mock_request(env, path, method="GET"):
    with closing(HTTPConnection("127.0.0.1", int(env["REPORT_LOAD_MOCK_PORT"]), timeout=4)) as client:
        client.request(method, path, body=b"" if method == "POST" else None)
        response = client.getresponse()
        if response.status != 200:
            raise RuntimeError(f"Report mock {path}: HTTP {response.status}")
        return json.loads(response.read())


def wait_until(check, process, seconds, description):
    deadline = time.monotonic() + seconds
    while not check():
        if process.poll() is not None:
            raise RuntimeError(f"k6 exited while waiting for {description}. See k6.log.")
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Timed out waiting for {description}. See k6.log.")
        time.sleep(0.15)


def fixture_command(action, fixture, env, *args, check=True, timeout=90):
    return subprocess.run([sys.executable, "-B", str(HERE / "stt_mixed_fixture.py"), action,
                           "--fixture", str(fixture), *args], env=env, check=check, timeout=timeout).returncode


def overlap_valid(stats, report_ids, start_ms):
    if not report_ids:
        return stats["requests"] == 0
    if stats["requests"] != len(report_ids):
        return False
    for rid in report_ids:
        intervals = stats["intervals"].get(str(rid), [])
        if len(intervals) != 1:
            return False
        period = intervals[0]
        if period["startMs"] > start_ms or (period["endMs"] or 0) < start_ms + WINDOW_MS:
            return False
    return True


def run_workload(env, fixture, data, output, monitor, experiment, variant, round_id):
    room_ids = {room["roomId"] for room in data["reportRooms"]}
    if len(room_ids) != (2 if variant == "B" else 0):
        raise ValueError("Unexpected report room count")
    k6_env = env.copy()
    with barrier_server(data["rooms"], data["audiencePerRoom"]) as barrier:
        origin = f"http://127.0.0.1:{env['REPORT_LOAD_BACKEND_PORT']}"
        command = ["k6", "run", "--quiet", "--summary-export", str(output / "k6-summary.json"),
                   "-e", f"FIXTURE_FILE={fixture.as_posix()}", "-e", f"BASE_URL={origin}",
                   "-e", f"CONTROL_URL=http://127.0.0.1:{barrier.server_port}",
                   "--tag", f"experiment={experiment}", "--tag", f"variant={variant}",
                   "--tag", f"round_id={round_id}"]
        configure_remote_write(command, k6_env)
        k6_env["K6_PROMETHEUS_RW_SERVER_URL"] = monitor.write_url
        command.append(str(HERE / "stt-mixed.js"))
        with (output / "k6.log").open("wb") as log:
            process = subprocess.Popen(command, env=k6_env, stdout=log, stderr=subprocess.STDOUT)
            try:
                wait_until(lambda: barrier.ready == barrier.expected, process, 95,
                           f"{len(barrier.expected)} connected actors")
                # Allow equal settling time for registrations and STOMP subscriptions in A and B.
                earliest = now_ms() + 12_000
                if variant == "B":
                    fixture_command("start-reports", fixture, env)
                    wait_until(lambda: set(mock_request(env, "/stats")["activeRooms"]) == room_ids,
                               process, 35, "two simultaneous provider calls")
                barrier.start_at = max(earliest, now_ms() + 3_000)
                barrier.released.set()
                start = barrier.start_at
                print(f"{variant}{round_id}: {len(barrier.ready)}명 준비 완료, 60초 측정", flush=True)
                until_end = (start + WINDOW_MS - now_ms()) / 1000
                try:
                    code = process.wait(timeout=max(0, until_end))
                except subprocess.TimeoutExpired:
                    code = None
                if variant == "B":
                    mock_request(env, "/release", "POST")
                if code is None:
                    code = process.wait(timeout=35)
            finally:
                if process.poll() is None:
                    stop_process(process)
                if variant == "B":
                    mock_request(env, "/release", "POST")
    return start, code


def measure(output, experiment, monitor, pair, variant, audience):
    round_id = str(pair)
    folder = output / f"{pair:02d}-{variant}"
    folder.mkdir()
    with load_environment(folder, f"{experiment}-{pair}-{variant.lower()}", gated_reports=True) as env, \
            tempfile.TemporaryDirectory() as private:
        fixture = Path(private).resolve() / "fixture.json"
        fixture_command("prepare", fixture, env, "--variant", variant, "--audience", str(audience))
        data = json.loads(fixture.read_bytes())
        with monitor.observe(env, variant, round_id):
            start, code = run_workload(env, fixture, data, folder, monitor, experiment, variant, round_id)
            verification = folder / "db-verification.json"
            db_code = fixture_command("verify", fixture, env, "--output", str(verification), check=False)
            db = json.loads(verification.read_bytes())  # Missing output is a harness error.
            stats = mock_request(env, "/stats")
            timing = {"startMs": start, "endMs": start + WINDOW_MS, "provider": stats}
            write_json(folder / "overlap.json", timing)
            if not overlap_valid(stats, [r["roomId"] for r in data["reportRooms"]], start):
                raise RuntimeError(f"{folder}: report overlap did not match {variant}")
            if code not in (0, 99):  # k6 uses 99 for breached thresholds.
                raise RuntimeError(f"{folder}: k6 could not finish ({code}). See k6.log.")
            hikari = monitor.measure_window(variant, round_id, start, start + WINDOW_MS)
        metrics = json.loads((folder / "k6-summary.json").read_bytes())["metrics"]
        def count(name):
            return metrics.get("stt_mixed_" + name, {}).get("count", 0)

        row = {"pair": pair, "variant": variant, "startMs": start, "endMs": start + WINDOW_MS,
               "integrityPassed": code == 0 and db_code == 0 and not db["failures"],
               "sttAttempts": count("save_attempts"), "sttSaved": count("save_success"),
               "sttP95Ms": metrics.get("stt_mixed_save_ms", {}).get("p(95)") if count("save_success") else None,
               "burstSamples": count("burst_success"),
               "burstP95Ms": metrics.get("stt_mixed_burst_ms", {}).get("p(95)") if count("burst_success") else None,
               "chatSent": count("chat_sent"), "chatReceived": count("chat_received"),
               "voteAttempts": count("vote_attempts"), "votesSaved": count("votes_success"),
               "hikari": hikari}
        row["sttGoalMet"] = row["sttP95Ms"] is not None and row["sttP95Ms"] <= 1000
        write_json(folder / "result.json", row)
        print(f"{variant}{pair}: STT p95 {row['sttP95Ms']}ms, "
              f"투표 성공 {row['votesSaved']}/{row['voteAttempts']}, "
              f"정합성 {'통과' if row['integrityPassed'] else '실패'}", flush=True)
        return row


def run(pairs, audience):
    experiment = f"{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:8]}"
    output = RESULTS / experiment
    output.mkdir(parents=True)
    print(f"결과 폴더: {output}", flush=True)
    with mixed_monitor(output, experiment) as monitor:
        result = {"experiment": experiment, "pairsRequested": pairs, "audiencePerRoom": audience,
                  "grafana": monitor.grafana_url, "runs": [], "pairDifferencesMs": []}
        write_json(output / "comparison.json", result)
        for pair in range(1, pairs + 1):
            rows = {}
            for variant in ("AB" if pair % 2 else "BA"):
                rows[variant] = measure(output, experiment, monitor, pair, variant, audience)
                result["runs"].append(rows[variant])
                write_json(output / "comparison.json", result)
            deltas = {key: rows["B"][key] - rows["A"][key] if None not in (rows["A"][key], rows["B"][key]) else None
                      for key in ("sttP95Ms", "burstP95Ms")}
            eligible = all(row["integrityPassed"] for row in rows.values())
            result["pairDifferencesMs"].append({"pair": pair, "comparable": eligible, **deltas})
            valid = [r["sttP95Ms"] for r in result["pairDifferencesMs"] if r["comparable"]]
            result["comparablePairs"] = len(valid)
            result["medianPairedSttP95DeltaMs"] = statistics.median(valid) if valid else None
            write_json(output / "comparison.json", result)
        print(f"유효 비교 {result['comparablePairs']}/{pairs}쌍, STT p95 차이 중앙값: "
              f"{result['medianPairedSttP95DeltaMs']}ms", flush=True)
        if result["comparablePairs"] != pairs:
            raise RuntimeError(f"일부 회차가 검증에 실패했습니다. {output / 'comparison.json'}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pairs", type=int, default=5, help="A/B 비교 반복 횟수 (기본 5)")
    parser.add_argument("--audience-per-room", type=int, choices=range(1, 51), metavar="1..50",
                        default=50, help="강연방별 청중 수 (기본 50)")
    args = parser.parse_args()
    if args.pairs < 1:
        parser.error("--pairs must be positive")
    try:
        run(args.pairs, args.audience_per_room)
    except KeyboardInterrupt:
        sys.exit(130)
    except (KeyError, OSError, ValueError, RuntimeError, subprocess.SubprocessError) as failure:
        sys.exit(str(failure))
