"""Compare 40-room reconnects with and without a single profile lookup before the burst."""

import argparse
import json
import re
import tempfile
import uuid
from datetime import datetime
from pathlib import Path

from load_stack import load_environment
from report_fixture import query
from stt_load import RESULTS, measure
from stt_reconnect_trace import read_traces
from stt_request_breakdown import summarize_breakdown


def write(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def enable_profile_timing(container):
    if not re.fullmatch(r"react-report-load-mysql-[A-Za-z0-9_.-]+", container):
        raise ValueError("Expected a disposable load-test database")
    query("""
        UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME IN
          ('events_statements_history_long','events_statements_cpu','events_stages_current',
           'events_stages_history_long');
        UPDATE performance_schema.setup_instruments
           SET ENABLED=IF(NAME IN ('stage/sql/Opening tables','stage/sql/executing'),'YES','NO'),
               TIMED=IF(NAME IN ('stage/sql/Opening tables','stage/sql/executing'),'YES','NO')
         WHERE NAME LIKE 'stage/%';
    """, container=container)


def profile_events(container):
    # Join stages to the actual profile SELECT. Keep counters and durations only.
    rows = query("""
        SELECT JSON_ARRAY(s.TIMER_WAIT/1e9, s.CPU_TIME/1e9, s.LOCK_TIME/1e9, s.ROWS_EXAMINED,
                   SUM(IF(g.EVENT_NAME='stage/sql/Opening tables',g.TIMER_WAIT/1e9,0)),
                   SUM(IF(g.EVENT_NAME='stage/sql/executing',g.TIMER_WAIT/1e9,0)),
                   COUNT(g.EVENT_ID))
          FROM performance_schema.events_statements_history_long s
          LEFT JOIN performance_schema.events_stages_history_long g
            ON g.THREAD_ID=s.THREAD_ID AND g.NESTING_EVENT_ID=s.EVENT_ID AND g.NESTING_EVENT_TYPE='STATEMENT'
         WHERE s.CURRENT_SCHEMA='report_load' AND s.DIGEST_TEXT LIKE 'SELECT %has_avatar%host_profile_photos%'
         GROUP BY s.THREAD_ID,s.EVENT_ID,s.TIMER_START,s.TIMER_WAIT,s.CPU_TIME,s.LOCK_TIME,s.ROWS_EXAMINED
         ORDER BY s.TIMER_START;
    """, container=container)
    return [dict(zip(("wallMs", "cpuMs", "tableLockMs", "rowsExamined", "openingTablesMs",
                      "executingMs", "stageEvents"), json.loads(row))) for row in rows]


def run(table_control=False):
    experiment = f"{datetime.now():%Y%m%d-%H%M%S}-cause-{uuid.uuid4().hex[:6]}"
    base = RESULTS / experiment
    base.mkdir(parents=True)
    # Counterbalance pool and warm-up order. Every condition occupies each ordinal position once.
    cold = [(10, False), (30, False)]
    warm = [(10, True), (30, True)]
    first, second = cold + warm, warm + cold
    rounds = ([(30, False), (30, True), (30, True), (30, False)] if table_control else
              first + first[::-1] + second + second[::-1])
    treatment = "preopenPhotos" if table_control else "warmProfile"
    if table_control:
        from stt_profile_waits import MYSQL_WAIT_OPTIONS, enable_profile_waits, preopen_concurrently, profile_opening_waits
    write(base / "run.json", {"rooms": 40, "backlog": 20, "batchSize": 5, "offlineSeconds": 10,
                              "rounds": [{"pool": p, treatment: w} for p, w in rounds]})
    print(f"결과 폴더: {base}", flush=True)
    results = []
    for i, (pool, treated) in enumerate(rounds, 1):
        warm_profile = treated and not table_control
        variant = ("users-photos" if treated else "users") if table_control else ("warm" if treated else "cold")
        label = f"{i:02d}-P{pool}-{variant}"
        folder = base / label
        folder.mkdir()
        settings = {"MAX_LIVE_ROOMS": "40", "DB_POOL_SIZE": None,
                    "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": "10" if pool == 10 else None,
                    "REPORT_LOAD_STT_POOL_TIMING": "true", "REPORT_LOAD_STT_REQUEST_TIMING": "true",
                    "REPORT_LOAD_STT_WARM_PROFILE": str(warm_profile).lower(),
                    "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2 -Xmx512m -Xlog:gc,safepoint:stdout:time,level,tags"}
        with load_environment(folder, experiment + "-" + label, backend_settings=settings,
                              mysql_options=MYSQL_WAIT_OPTIONS if table_control else ()) as env, tempfile.TemporaryDirectory() as tmp:
            container = env["REPORT_LOAD_MYSQL_CONTAINER"]
            enable_profile_timing(container)
            setup = None
            if table_control:
                def setup():
                    write(folder / "table-preparation.json", preopen_concurrently(container, photos=treated))
                    enable_profile_waits(container)
            result = measure(40, 20, 10, 5, True, env, Path(tmp).resolve() / "rooms.json", folder, True, setup)
            events = profile_events(container)
            if table_control:
                write(folder / "profile-waits.json", profile_opening_waits(container))
        if result["observedPoolMaximum"] != pool:
            raise RuntimeError(f"{label}: pool cap mismatch")
        write(folder / "profile-events.json", events)
        write(folder / "request-breakdown.json", summarize_breakdown(read_traces(folder / "k6.log")))
        results.append({**result, treatment: treated, "profileEvents": len(events)})
        write(base / "comparison.json", results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--table-control", action="store_true",
                        help="풀 30개에서 DB 세션 30개가 프로필 사진 테이블을 미리 열었을 때와 대조군을 비교")
    run(parser.parse_args().table_control)
