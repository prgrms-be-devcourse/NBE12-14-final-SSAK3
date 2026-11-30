"""Inspect waits during the profile SELECT's Opening tables stage on a disposable MySQL."""

import json
import re
import subprocess
from collections import defaultdict

from report_fixture import query


# Permanent MySQL mutex instances can only be instrumented reliably from startup.
# Keep high-frequency unrelated waits out of the history ring in these dedicated runs.
WAIT_PATTERNS = (
    "wait/synch/%/sql/%LOCK_open%", "wait/synch/%/sql/%COND_open%",
    "wait/synch/%/sql/%table_cache%", "wait/synch/%/sql/%TABLE_SHARE%",
    "wait/synch/%/sql/%dd::cache%", "wait/synch/%/sql/%MDL%",
    "wait/synch/%/innodb/%dict%", "wait/lock/metadata/sql/mdl",
    "wait/io/file/innodb/innodb_data_file", "wait/io/file/sql/binlog%",
)
MYSQL_WAIT_OPTIONS = (
    "--performance-schema-events-waits-history-long-size=100000",
    "--performance-schema-instrument=wait/%=OFF",
    *(f"--performance-schema-instrument={pattern}=ON" for pattern in WAIT_PATTERNS),
)


def check_container(container):
    if not re.fullmatch(r"react-report-load-mysql-[A-Za-z0-9_.-]+", container):
        raise ValueError("Expected a disposable load-test MySQL container")


def enable_profile_waits(container):
    check_container(container)
    query("""
        UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME IN
            ('events_waits_current','events_waits_history_long');
    """, container=container)


def preopen_concurrently(container, *, photos, sessions=30):
    """Keep every worker's HANDLERs open until all distinct sessions report ready."""
    check_container(container)
    if type(photos) is not bool or type(sessions) is not int or not 1 <= sessions <= 64:
        raise ValueError("Expected a boolean photo-table flag and 1 to 64 fixture sessions")
    # One docker exec avoids 30 simultaneous host Docker CLI processes. mysql -n flushes
    # the synthetic ready marker after executing OPEN even though stdin stays open.
    script = r'''
        set -eu
        umask 077
        tmp=$(mktemp -d)
        pids=""
        cleanup() {
            touch "$tmp/release"
            for pid in $pids; do wait "$pid" || :; done
            rm -f "$tmp"/out.* "$tmp/release"
            rmdir "$tmp"
        }
        trap cleanup EXIT
        workers=$1
        photos=$2
        worker() {
            i=$1
            {
                echo 'HANDLER users OPEN;'
                if [ "$photos" = yes ]; then echo 'HANDLER host_profile_photos OPEN;'; fi
                echo "SELECT CONCAT('ready:', CONNECTION_ID());"
                while [ ! -f "$tmp/release" ]; do sleep 0.1; done
                if [ "$photos" = yes ]; then echo 'HANDLER host_profile_photos CLOSE;'; fi
                echo 'HANDLER users CLOSE;'
                echo "SELECT 'closed';"
            } | MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --database=report_load \
                          --batch --skip-column-names --unbuffered >"$tmp/out.$i" 2>/dev/null
        }
        i=1
        while [ "$i" -le "$workers" ]; do
            worker "$i" &
            pids="$pids $!"
            i=$((i + 1))
        done
        tick=0
        while [ "$tick" -lt 150 ]; do
            ready=$(cat "$tmp"/out.* 2>/dev/null | sed -n 's/^ready:\([0-9][0-9]*\)$/\1/p' | sort -u | wc -l)
            [ "$ready" -eq "$workers" ] && break
            tick=$((tick + 1))
            sleep 0.1
        done
        [ "$ready" -eq "$workers" ] || exit 2
        touch "$tmp/release"
        for pid in $pids; do wait "$pid" || exit 3; done
        closed=$(cat "$tmp"/out.* | grep -cx closed)
        [ "$closed" -eq "$workers" ] || exit 4
        echo "$ready $closed"
    '''
    result = subprocess.run(["docker", "exec", "-i", "--", container, "sh", "-s", "--",
                             str(sessions), "yes" if photos else "no"], input=script.encode("utf-8"),
                            capture_output=True, timeout=60)
    if result.returncode or result.stdout.split() != [str(sessions).encode("ascii")] * 2:
        raise RuntimeError(f"Table warm-up failed to confirm {sessions} overlapping sessions and clean closes "
                           f"(exit {result.returncode})")
    return {"sessionsReadyTogether": sessions, "sessionsClosed": sessions,
            "overlappingUserTableHandles": sessions, "overlappingPhotoTableHandles": sessions if photos else 0}


def union_length(spans):
    total = 0
    end = 0
    for left, right in sorted(spans):
        total += max(0, right - max(end, left))
        end = max(end, right)
    return total


def profile_opening_waits(container, expected_profiles=40):
    check_container(container)
    stage_rows = query("""
        SELECT JSON_ARRAY(s.THREAD_ID,s.EVENT_ID,s.TIMER_WAIT,s.CPU_TIME,
                          g.EVENT_ID,g.END_EVENT_ID,g.TIMER_WAIT)
        FROM performance_schema.events_statements_history_long s
        LEFT JOIN performance_schema.events_stages_history_long g
          ON g.THREAD_ID=s.THREAD_ID AND g.NESTING_EVENT_TYPE='STATEMENT'
         AND g.NESTING_EVENT_ID=s.EVENT_ID AND g.EVENT_NAME='stage/sql/Opening tables'
        WHERE s.CURRENT_SCHEMA='report_load' AND s.DIGEST_TEXT LIKE 'SELECT %has_avatar%host_profile_photos%'
        ORDER BY s.TIMER_START,g.EVENT_ID;
    """, container=container)
    stages = defaultdict(list)
    statements = {}
    for row in stage_rows:
        thread, stmt, wall, cpu, event, last, elapsed = json.loads(row)
        key = (thread, stmt)
        statements.setdefault(key, {"sqlMs": wall / 1e9, "cpuMs": cpu / 1e9 if cpu is not None else None,
                                    "openingMs": 0, "waits": [], "waitSpans": []})
        if event is not None:
            if None in (last, elapsed):
                raise RuntimeError("Missing timer on completed Opening tables stage")
            stages[thread].append((stmt, event, last))
            statements[key]["openingMs"] += elapsed / 1e9
    if len(statements) != expected_profiles or not stages:
        raise RuntimeError(f"Expected {expected_profiles} retained profile SELECTs, got {len(statements)}")
    # Read only the relevant EVENT_ID range for each session. MySQL wait and stage
    # timers use different clocks, so use event IDs alone to match children to a stage.
    relevant_ids = " OR ".join(
        f"(THREAD_ID={thread} AND EVENT_ID BETWEEN {min(s[1] for s in group)} AND {max(s[2] for s in group)})"
        for thread, group in stages.items())
    rows = query(f"""
        SELECT JSON_ARRAY('ring', COUNT(*), @@performance_schema_events_waits_history_long_size)
          FROM performance_schema.events_waits_history_long;
        SELECT JSON_ARRAY('instrument', NAME) FROM performance_schema.setup_instruments
         WHERE NAME LIKE 'wait/%' AND ENABLED='YES' AND TIMED='YES' ORDER BY NAME;
        SELECT JSON_ARRAY('wait', THREAD_ID,EVENT_ID,EVENT_NAME,NESTING_EVENT_ID,NESTING_EVENT_TYPE,
                          TIMER_START,TIMER_END,TIMER_WAIT)
          FROM performance_schema.events_waits_history_long
         WHERE EVENT_NAME LIKE 'wait/%' AND ({relevant_ids});
    """, container=container)
    instruments = []
    ring = None
    for row in rows:
        kind, *fields = json.loads(row)
        if kind == "ring":
            count, capacity = fields
            ring = {"rows": count, "capacity": capacity, "coversFirstOpening": count < capacity}
        elif kind == "instrument":
            instruments.append(fields[0])
        else:
            thread, event, name, parent, parent_type, start, end, elapsed = fields
            if None in (start, end, elapsed):
                continue
            for stmt, stage, last in stages[thread]:
                if not stage < event <= last:
                    continue
                direct_stage = parent_type == "STAGE" and parent == stage
                # Synchronous events in this thread have ascending IDs. A direct
                # statement child strictly inside this stage's inclusive event range
                # belongs to the stage even if that wait uses a different timer.
                nested = parent_type == "WAIT" and parent is not None and stage < parent <= last
                direct_stmt = parent_type == "STATEMENT" and parent == stmt
                if direct_stage or nested or direct_stmt:
                    statement = statements[(thread, stmt)]
                    statement["waits"].append((name, elapsed, direct_stage))
                    # All wait spans share one timer domain; the stage timer can be
                    # offset from this domain by more than an entire short query.
                    statement["waitSpans"].append((start, end))
                    break
    if not ring or not ring["coversFirstOpening"]:
        raise RuntimeError("Wait history was overwritten before the earliest profile opening stage")
    required = {"wait/synch/mutex/sql/LOCK_open", "wait/synch/mutex/sql/LOCK_table_cache",
                "wait/lock/metadata/sql/mdl"}
    if not required.issubset(instruments):
        raise RuntimeError("Missing MySQL table-open wait instruments: " + str(sorted(required.difference(instruments))))
    totals = defaultdict(lambda: {"count": 0, "directStageCount": 0, "sumMs": 0, "maxMs": 0})
    samples = []
    for statement in statements.values():
        waits = statement.pop("waits")
        union_ms = union_length(statement.pop("waitSpans")) / 1e9
        samples.append({**statement, "waitCount": len(waits), "observedWaitUnionMs": union_ms})
        for name, elapsed, direct in waits:
            total = totals[name]
            total["count"] += 1
            total["directStageCount"] += int(direct)
            total["sumMs"] += elapsed / 1e9
            total["maxMs"] = max(total["maxMs"], elapsed / 1e9)
    return {"statements": samples, "ring": ring, "enabledWaitInstruments": instruments,
            "openingStages": sum(map(len, stages.values())),
            "sumOpeningMs": sum(s["openingMs"] for s in samples),
            "sumObservedWaitUnionMs": sum(s["observedWaitUnionMs"] for s in samples),
            "waitsByName": dict(sorted(totals.items(), key=lambda pair: -pair[1]["sumMs"]))}
