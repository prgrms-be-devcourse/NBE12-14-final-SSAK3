"""Measure simultaneous STT backlog uploads on a disposable local stack."""

import argparse
import json
import re
import subprocess
import sys
import tempfile
import uuid
from contextlib import nullcontext
from datetime import datetime
from pathlib import Path

from load_stack import BACKEND, configure_remote_write, load_environment, remote_write_enabled
from stt_reconnect_monitor import observe_backend, summarize_backend
from stt_reconnect_trace import read_traces, summarize_requests


HERE = Path(__file__).resolve().parent
RESULTS = BACKEND / "build" / "reports" / "stt-reconnect"


def positive_int(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("1 이상의 정수를 입력하세요.")
    return number


def measure(rooms, backlog, offline_seconds, batch_size, compare, env, fixture, output, diagnostics=False,
            after_prepare=None):
    fixture_cli = [sys.executable, "-B", str(HERE / "stt_fixture.py")]
    print(f"강사 {rooms}명의 로그인 및 STT 세션 준비 중…", flush=True)
    subprocess.run([
        *fixture_cli, "prepare", "--rooms", str(rooms), "--backlog", str(backlog),
        "--offline-seconds", str(offline_seconds), "--fixture", str(fixture),
    ], env=env, check=True)
    if after_prepare is not None:
        after_prepare()

    summary = output / "k6-summary.json"
    command = [
        "k6", "run", "--quiet", "--summary-export", str(summary),
        "-e", f"BASE_URL=http://127.0.0.1:{env['REPORT_LOAD_BACKEND_PORT']}/api/v1",
        "-e", f"STT_FIXTURE={fixture.as_posix()}",
        "-e", f"STT_BATCH_SIZE={batch_size}", "-e", f"STT_COMPARE={str(compare).lower()}",
        "--tag", f"run_id={output.name}", "--tag", f"rooms={rooms}", "--tag", f"backlog={backlog}",
        "--tag", f"batch_size={batch_size}",
    ]
    k6_env = env.copy()
    if diagnostics:
        command.extend(["-e", "STT_DIAGNOSTICS=true", "--log-format", "raw"])
        if k6_env.get("REPORT_LOAD_STT_REQUEST_TIMING") == "true":
            command.extend(["-e", "STT_REQUEST_TIMING=true", "-e",
                            "STT_WARM_PROFILE=" + k6_env.get("REPORT_LOAD_STT_WARM_PROFILE", "false")])
    if not compare and not k6_env.get("K6_OUT") and remote_write_enabled():
        configure_remote_write(command, k6_env, trend_stats="p(95),p(99),max")
        print(f"Grafana Explore에서 볼 실행 ID: {output.name}", flush=True)
    command.append(str(HERE / "stt-reconnect.js"))

    print(f"{rooms}개 방 재연결 측정 중 (방마다 밀린 발언 {backlog}건, 요청당 최대 {batch_size}건)…", flush=True)
    log_path = output / "k6.log"
    with log_path.open("wb") as log, (observe_backend(env, output) if diagnostics else nullcontext()):
        k6 = subprocess.run(command, env=k6_env, stdout=log, stderr=subprocess.STDOUT)

    samples = {}
    for rid, anchor, duration in re.findall(rb"stt-room-drained (\d+) (\d+) (\d+)", log_path.read_bytes()):
        room_id = rid.decode("ascii")
        if room_id in samples:
            raise RuntimeError(f"중복된 방 측정값: {room_id}")
        samples[room_id] = {"anchorMs": int(anchor), "drainMs": int(duration)}
    timing_path = output / "room-timings.json"
    timing_path.write_text(json.dumps(samples, indent=2) + "\n", encoding="utf-8")

    # Inspect the database even when a k6 threshold failed.
    verification = output / "db-verification.json"
    timing_check = ["--samples", str(timing_path)] if len(samples) == rooms else []
    db = subprocess.run([*fixture_cli, "verify", "--fixture", str(fixture),
                         "--batch-size", str(batch_size), "--output", str(verification), *timing_check], env=env)
    if k6.returncode or db.returncode or len(samples) != rooms:
        raise RuntimeError(f"검증 실패 (k6={k6.returncode}, DB={db.returncode}, 방별 측정={len(samples)}/{rooms}). 결과 폴더: {output}")
    observed = {}
    if diagnostics:
        traces = read_traces(log_path)
        expected_phases = ["auth", "write", "replay"] + ["write"] * ((backlog - 1) // batch_size)
        for trace in traces:
            if [request["phase"] for request in trace["requests"]] != expected_phases:
                raise RuntimeError(f"방 {trace['roomId']}의 HTTP 단계 수 또는 순서가 예상과 다릅니다.")
            if any(request["phase"] != "auth" and request["poolAcquireMs"] is None for request in trace["requests"]):
                raise RuntimeError(f"방 {trace['roomId']}의 JDBC 획득 시간 누락")
        http = summarize_requests(traces)
        server = summarize_backend(output, http["startMs"], http["endMs"])
        observed["observedPoolMaximum"] = server["observedPoolMaximum"]
        (output / "diagnostics.json").write_text(json.dumps({"http": http, "server": server}, indent=2) + "\n",
                                                encoding="utf-8")
    metrics = json.loads(summary.read_text(encoding="utf-8"))["metrics"]
    db_result = json.loads(verification.read_text(encoding="utf-8"))
    save_time = metrics["stt_segment_save_ms" if batch_size == 1 else "stt_batch_save_ms"]
    drain = metrics["stt_backlog_drain_ms"]
    print(f"DB 검증 {db_result['verified']}/{rooms}개 방 | 신규 저장 요청 p95 {save_time['p(95)']:.1f}ms"
          f" | 방별 재전송 완료 p95 {drain['p(95)'] / 1000:.2f}초, 최대 {drain['max'] / 1000:.2f}초", flush=True)
    return {"run": output.name, "rooms": rooms, "batchSize": batch_size,
            "newWriteRequests": metrics["stt_backlog_write_requests"]["count"],
            "replayWriteRequests": metrics["stt_backlog_replays"]["count"],
            "drainMs": drain, "liveSaveMs": metrics["stt_live_save_ms"],
            "newWriteRequestMs": save_time, "reconnectOffsetMs": metrics["stt_reconnect_offset_ms"],
            "roomDrainMs": {k: v["drainMs"] for k, v in samples.items()},
            "k6Exit": k6.returncode, "httpFailureRate": metrics["http_req_failed"]["value"], "db": db_result, **observed}


def run(rooms, backlog, offline_seconds, batch_size=1, compare=False, blocks=2, diagnostics=False, pool_pair=None,
        compare_default_pool=False):
    run_id = f"{datetime.now():%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:10]}"
    output = RESULTS / run_id
    output.mkdir(parents=True)
    is_comparison = bool(compare or pool_pair or compare_default_pool)
    if compare_default_pool:
        diagnostics = True
        # Each four-round block contains every condition once. Reverse both the pool and
        # write order across blocks so each condition occupies each position once.
        control = [(1, 10), (5, 10)]
        app_default = [(1, None), (5, None)]
        control_first = control + app_default
        default_first = app_default + control
        rounds = control_first + control_first[::-1] + default_first + default_first[::-1]
    elif pool_pair:
        first, second = pool_pair
        rounds = [(batch_size, pool) for pool in [first, second, second, first] * blocks]
    else:
        variants = [1, 5, 5, 1] * blocks if compare else [batch_size]
        rounds = [(size, 10 if compare else None) for size in variants]
    settings = {"MAX_LIVE_ROOMS": str(max(6, rooms))}
    if is_comparison:
        settings["JAVA_TOOL_OPTIONS"] = "-XX:ActiveProcessorCount=2 -Xmx512m"
    if compare:
        settings["SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"] = "10"
    if diagnostics:
        settings["REPORT_LOAD_STT_POOL_TIMING"] = "true"
        settings["JAVA_TOOL_OPTIONS"] = (settings.get("JAVA_TOOL_OPTIONS", "") +
                                         " -Xlog:gc,safepoint:stdout:time,level,tags").strip()
    parameters = {"rooms": rooms, "backlog": backlog, "offlineSeconds": offline_seconds,
                  "batchSizes": [size for size, _ in rounds], "backendSettings": settings}
    if pool_pair:
        parameters["poolSizes"] = [pool for _, pool in rounds]
    if compare_default_pool:
        parameters["poolSizes"] = [pool if pool is not None else "application-default" for _, pool in rounds]
    if diagnostics:
        parameters["diagnostics"] = True
    (output / "run.json").write_text(json.dumps(parameters) + "\n", encoding="utf-8")
    print(f"결과 폴더: {output}", flush=True)
    results = []
    for index, (size, pool) in enumerate(rounds, 1):
        variant = f"P{pool}" if pool_pair else ("A" if size == 1 else "B")
        if compare_default_pool:
            variant += "-P10" if pool == 10 else "-default"
        label = f"{index:02d}-{variant}"
        folder = output / label if is_comparison else output
        folder.mkdir(exist_ok=True)
        round_settings = dict(settings)
        if compare_default_pool:
            round_settings.update(DB_POOL_SIZE=None, SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=None)
        if pool is not None:
            round_settings["SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"] = str(pool)
        with load_environment(folder, run_id + "-" + label, backend_settings=round_settings) as env, tempfile.TemporaryDirectory() as directory:
            row = measure(rooms, backlog, offline_seconds, size, is_comparison, env,
                          Path(directory).resolve() / "rooms.json", folder, diagnostics)
        if pool_pair:
            row["poolSize"] = pool
        if compare_default_pool:
            row["poolSize"] = row["observedPoolMaximum"]
            if pool is not None and row["poolSize"] != pool:
                raise RuntimeError(f"Hikari 풀 실측값 {row['poolSize']}개, 대조군 설정 {pool}개")
        results.append(row)
        (output / "comparison.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="여러 강사의 STT 재연결과 밀린 발언 저장을 측정합니다.")
    parser.add_argument("rooms", type=positive_int, help="동시에 재연결할 강연방 수")
    parser.add_argument("--backlog", type=positive_int, default=20, help="방마다 밀린 발언 수 (기본 20건)")
    parser.add_argument("--offline-seconds", type=positive_int, default=10, help="전송이 끊긴 시간 (기본 10초)")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--batch-size", type=int, choices=[1, 5], default=1, help="재연결 저장 요청당 최대 발언 수")
    mode.add_argument("--compare", action="store_true", help="단건 A와 최대 5건 B를 ABBA 순서로 반복 비교")
    mode.add_argument("--compare-default-pool", action="store_true",
                      help="풀 10개와 앱 기본값에서 단건·5건 배치를 조건별 4회씩 계측 비교")
    parser.add_argument("--compare-pools", type=positive_int, nargs=2, metavar=("P1", "P2"),
                        help="저장 방식을 고정하고 Hikari 풀 두 크기를 P1-P2-P2-P1 순서로 비교")
    parser.add_argument("--blocks", type=positive_int, help="네 회차를 반복할 횟수 (저장 방식 비교 기본 2, 풀 비교 기본 1)")
    parser.add_argument("--diagnostics", action="store_true", help="요청별 HTTP·DB 연결 획득 시간, MySQL 및 JVM 지표 수집")
    args = parser.parse_args()
    if args.compare_pools and (args.compare or args.compare_default_pool or args.compare_pools[0] == args.compare_pools[1]):
        parser.error("--compare-pools는 저장 방식을 고정하고 서로 다른 두 풀 크기를 비교합니다.")
    if args.blocks is not None and not (args.compare or args.compare_pools):
        parser.error("--blocks는 --compare 또는 --compare-pools와 함께 사용하세요.")
    try:
        run(args.rooms, args.backlog, args.offline_seconds, args.batch_size, args.compare,
            args.blocks or (1 if args.compare_pools else 2), args.diagnostics, args.compare_pools, args.compare_default_pool)
    except KeyboardInterrupt:
        sys.exit(130)
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
