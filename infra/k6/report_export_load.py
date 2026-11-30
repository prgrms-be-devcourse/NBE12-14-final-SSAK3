"""Compare live traffic with zero and twenty PDF conversions on a disposable local stack."""

import argparse
import io
import json
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path
from http.client import HTTPException
from urllib.request import ProxyHandler, Request, build_opener
from zipfile import ZipFile

from load_stack import BACKEND, load_environment
from stt_mixed_load import fixture_command, mock_request, now_ms, write_json
from stt_pool_scale import traffic


HERE = Path(__file__).resolve().parent
HTTP = build_opener(ProxyHandler({}))


def sample_report(minutes):
    start = datetime(2026, 11, 1, tzinfo=timezone.utc)
    windows = []
    for index in range(minutes):
        instant = start + timedelta(minutes=index)
        lo, hi = instant.isoformat(), (instant + timedelta(minutes=1)).isoformat()
        windows.append({"startAt": lo, "endAt": hi, "sttGaps": [], "polls": [], "understandingChecks": [],
                        "audienceOpinions": [], "sttSegments": [{"segmentId": index + 1, "startAt": lo,
                        "endAt": hi, "transcript": f"{index + 1}분 강연 발언입니다. 저장한 근거를 함께 확인합니다."}],
                        "chatMessages": [{"messageId": index + 1, "createdAt": lo, "text": "다음 사례를 보여주세요."}]})
    return {"overview": {"mainInterests": [], "reviewPoints": [], "suggestions": []},
            "timeline": windows, "dataLimitations": [], "followUp": {"status": "NO_QUESTIONS", "groups": []}}


def fixture_stage(action, file, out):
    # The runner supplies only ephemeral loopback ports and a dedicated MySQL container.
    import report_fixture
    from stt_fixture import isolated_stack
    from stt_mixed_fixture import database_records, verify_room
    isolated_stack()
    rooms = json.loads(file.read_bytes())["rooms"]
    if action == "verify":
        saved = database_records(rooms)
        receipts = {r["roomId"]: r for r in json.loads((out / "receipts.json").read_bytes())}
        checks = [verify_room(r, 50, saved[r["roomId"]], "GENERAL" if i < 3 else "UNDERSTANDING", receipts)
                  for i, r in enumerate(rooms)]
        write_json(out / "db-checks.json", checks)
        return
    payload = json.dumps(sample_report(30), ensure_ascii=False).encode().hex()
    sql = [f"SET @host=(SELECT host_user_id FROM lecture_rooms WHERE id={int(rooms[0]['roomId'])});",
           f"SET @content=CONVERT(UNHEX('{payload}') USING utf8mb4);", "START TRANSACTION;"]
    for n in range(20):
        sql.append(f"""INSERT INTO lecture_rooms(host_user_id,title,join_code,status,created_at,started_at,ended_at)
              VALUES(@host,'강연 예시 {n+1}', LEFT(UUID(), 32),'ENDED','2026-11-01 09:00:00',
                     '2026-11-01 09:00:00','2026-11-01 09:30:00');
              SET @rid=LAST_INSERT_ID();
              INSERT INTO lecture_reports(lecture_room_id,status,content,created_at,generated_at)
              VALUES(@rid,'COMPLETED',@content,NOW(),NOW());
              SELECT @rid;""")
    sql.append("COMMIT;")
    write_json(out / "report-ids.json", [int(v) for v in report_fixture.query("\n".join(sql))])


def export(env, host, ids, folder):
    url = f"http://127.0.0.1:{env['REPORT_LOAD_BACKEND_PORT']}/api/v1/report-exports"
    headers = {"Cookie": "; ".join(f"{k}={v}" for k, v in host["cookies"].items()),
               host["csrf"]["headerName"]: host["csrf"]["token"], "Content-Type": "application/json"}
    body = json.dumps({"requestKey": str(uuid.uuid4()), "roomIds": ids}).encode()
    start = now_ms()
    with HTTP.open(Request(url, data=body, headers=headers), timeout=15) as response:
        assert response.status == 202
        export_id = json.load(response)["data"]["id"]
    accepted = now_ms()
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        with HTTP.open(Request(f"{url}/{export_id}", headers=headers), timeout=10) as response:
            state = json.load(response)["data"]
        if not state["processing"]:
            break
        time.sleep(0.20)
    if state["readyCount"] != 20 or not state["downloadable"]:
        raise RuntimeError(f"PDF conversion failed: {state['readyCount']}/20")
    ready = now_ms()
    with HTTP.open(Request(f"{url}/{export_id}/download", headers=headers), timeout=30) as response:
        data = response.read()
    with ZipFile(io.BytesIO(data)) as archive:
        names = archive.namelist()
        if len(names) != 20 or len(set(names)) != 20 or archive.testzip() or any(
                not archive.read(n).startswith(b"%PDF-") for n in names):
            raise RuntimeError("Invalid export ZIP")
    (folder / "reports.zip").write_bytes(data)
    return {"requestedMs": start, "acceptedMs": accepted - start, "readyMs": ready - start,
            "readyAtMs": ready, "zipBytes": len(data), "uniquePdfs": len(names)}


def observe(env, volume, stop, samples):
    url = f"http://127.0.0.1:{env['REPORT_LOAD_MONITOR_PORT']}/actuator/prometheus"
    while not stop.is_set():
        try:
            with HTTP.open(url, timeout=3) as response:
                lines = response.read().decode().splitlines()
        except (OSError, HTTPException):
            samples.append({"at": now_ms(), "scrapeFailed": True})
            stop.wait(1)
            continue
        sample = {"at": now_ms(), "pdfDiskBytes": sum(p.stat().st_size for p in volume.glob("*.pdf") if p.is_file())}
        for line in lines:
            if not line or line.startswith("#"):
                continue
            name, _, value = line.rpartition(" ")
            if name in ("process_cpu_usage", "process_resident_memory_bytes") or name.startswith("hikaricp_connections_pending{"):
                sample[name.split("{")[0]] = float(value)
            if name.startswith("jvm_memory_used_bytes{") and 'area="heap"' in name:
                sample["heapBytes"] = sample.get("heapBytes", 0) + int(float(value))
        samples.append(sample)
        stop.wait(1)


def run_round(folder, run_id, variant):
    volume = folder / "pdf-files"
    with load_environment(folder, run_id, backend_settings={"REPORT_LOAD_STT_POOL_TIMING": "true",
            "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2 -Xmx512m",
            "APP_REPORT_EXPORT_DIRECTORY": str(volume)}) as env, tempfile.TemporaryDirectory() as private:
        fixture = Path(private) / "fixture.json"
        fixture_command("prepare", fixture, env, "--variant", "A", "--scale", "--rooms", "6", "--audience", "50",
                        timeout=180)
        manifest = json.loads(fixture.read_bytes())
        def stage(action):
            subprocess.run([sys.executable, "-B", __file__, action, str(fixture), str(folder)], env=env, check=True)
        stage("seed")
        ids = json.loads((folder / "report-ids.json").read_bytes())
        samples, conversions = [], []
        stop = threading.Event()
        with ThreadPoolExecutor(max_workers=2) as pool:
            sampler = pool.submit(observe, env, volume, stop, samples)
            def submit():
                conversions.append(pool.submit(export, env, manifest["rooms"][0], ids, folder))
            try:
                start, _, k6_code, receipts = traffic(env, fixture, manifest, folder, None, run_id, variant, 1,
                                                      during_burst=submit)
                pdf = conversions[0].result() if conversions else None
            finally:
                stop.set()
                sampler.result()
        stage("verify")
        checks = json.loads((folder / "db-checks.json").read_bytes())
        metrics = json.loads((folder / "k6-summary.json").read_bytes())["metrics"]
        window = [s for s in samples if start <= s["at"] < start + 60000]
        write_json(folder / "resource-samples.json", window)
        def metric(name, key):
            return metrics.get("stt_mixed_" + name, {}).get(key, 0)
        result = {"variant": variant, "export": pdf, "rooms": receipts, "k6Exit": k6_code,
                  "sttP95Ms": metric("save_ms", "p(95)"), "voteP95Ms": metric("vote_ms", "p(95)"),
                  "chatP95Ms": metric("chat_ms", "p(95)"), "sttAttempts": metric("save_attempts", "count"),
                  "sttSuccess": metric("save_success", "count"), "votes": metric("votes_success", "count"),
                  "voteAttempts": metric("vote_attempts", "count"), "chatReceived": metric("chat_received", "count"),
                  "dbDiscrepancies": [c["failedChecks"] for c in checks if c["failedChecks"]],
                  "missingAcknowledged": sum(len(c["acknowledgedButMissingSttKeys"] or []) for c in checks),
                  "httpFailureRate": metrics["http_req_failed"]["value"],
                  "providerCalls": mock_request(env, "/stats")["requests"],
                  "goodScrapes": sum("heapBytes" in s for s in window),
                  "failedScrapes": sum(s.get("scrapeFailed", False) for s in window),
                  "peakResources": {k: max(s[k] for s in window if k in s)
                                    for k in set().union(*window) - {"at", "scrapeFailed"}}}
        if pdf and not (start <= pdf["requestedMs"] < pdf["readyAtMs"] <= start + 60000):
            raise RuntimeError("Conversion did not complete within the measured workload")
        write_json(folder / "result.json", result)
        print(json.dumps(result, ensure_ascii=True), flush=True)
        return result


if __name__ == "__main__":
    if sys.argv[1:2] in (["seed"], ["verify"]):
        fixture_stage(sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3]))
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--order", choices=["ABBA", "AB", "BA", "A", "B"], default="ABBA")
        args = parser.parse_args()
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:5]
        output = BACKEND / "build/reports/pdf-export-load" / stamp
        output.mkdir(parents=True)
        print(output, flush=True)
        rounds = []
        for i, letter in enumerate(args.order, 1):
            folder = output / f"{i}-{letter}"
            folder.mkdir()
            rounds.append(run_round(folder, f"pdf-{stamp}-{i}", letter))
            write_json(output / "comparison.json", rounds)
