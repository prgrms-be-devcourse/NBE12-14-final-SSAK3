"""Capture bounded InnoDB wait edges with one read-only mysql session."""
import argparse
import json
import math
import queue
import re
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path


LIMIT = 128
SENTINEL = "MYSQL_LOCK_SAMPLE_END"
# No credential values leave the container or appear in argv. Optional existing
# option file must be mysql's first option. --skip-reconnect retains session identity.
CLIENT = """
set -eu
if [ -n "$1" ]; then
    set -- "--defaults-extra-file=$1"
else
    export MYSQL_PWD="${MYSQL_ROOT_PASSWORD:-}"
    set -- --user=root
fi
exec mysql "$@" --protocol=SOCKET --database="${MYSQL_DATABASE:?}" \
    --batch --raw --skip-column-names --unbuffered --skip-reconnect --connect-timeout=3
"""

CAPABILITIES = """
SELECT JSON_OBJECT(
  'atMs', CAST(UNIX_TIMESTAMP(NOW(3))*1000 AS UNSIGNED),
  'version', SUBSTRING_INDEX(VERSION(), '-', 1),
  'serverId', @@GLOBAL.server_id,
  'performanceSchema', @@performance_schema,
  'historyRowsPerThread', @@performance_schema_events_statements_history_size,
  'consumers', (SELECT JSON_OBJECTAGG(NAME, ENABLED) FROM performance_schema.setup_consumers
    WHERE NAME IN ('global_instrumentation','thread_instrumentation',
                   'events_statements_current','events_statements_history','statements_digest'))
);
"""


def safe_identifier(expr):
    return f"IF(REGEXP_LIKE({expr}, '^[A-Za-z0-9_$]{{1,64}}$', 'c'), {expr}, NULL)"


def statement(alias, source, latest=False):
    fields = f"""'source', {source}, 'eventId', {alias}.EVENT_ID,
        'digest', {alias}.DIGEST,
        'operation', IF({alias}.EVENT_NAME LIKE 'statement/%', {alias}.EVENT_NAME, NULL)"""
    if latest:
        fields += f", 'state', IF({alias}.END_EVENT_ID IS NULL,'executing','last_completed')"
    return f"IF({alias}.EVENT_ID IS NULL, NULL, JSON_OBJECT({fields}))"


def endpoint(prefix):
    thread, lock, current, history = (prefix + c for c in ("t", "l", "c", "h"))
    side = "REQUESTING" if prefix == "w" else "BLOCKING"
    event = "e." + side + "_EVENT_ID"
    within_current = f"{current}.EVENT_ID <= {event} AND ({current}.END_EVENT_ID >= {event} OR {current}.END_EVENT_ID IS NULL)"
    # InnoDB reports when it created the lock structure. A statement covering
    # that event can differ from the SQL which initially changed/locked a row.
    locked_statement = f"""CASE WHEN {within_current}
        THEN {statement(current, "'current_event_range'")}
        ELSE {statement(history, "'history_event_range'")} END"""
    obj = f"""JSON_OBJECT('connectionId', {thread}.PROCESSLIST_ID,
        'threadId', e.{side}_THREAD_ID, 'lockEventId', {event},
        'transactionId', CAST(e.{side}_ENGINE_TRANSACTION_ID AS CHAR),
        'tableName', {safe_identifier(lock+'.OBJECT_NAME')},
        'indexName', {safe_identifier(lock+'.INDEX_NAME')},
        'lockType', {lock}.LOCK_TYPE, 'lockMode', {lock}.LOCK_MODE,
        'lockStatus', {lock}.LOCK_STATUS, 'lockStatement', {locked_statement},
        'latestStatement', {statement(current, "'latest_instrumented'", True)})"""
    # The history ring lives on each thread. The join only searches this
    # thread's recent statements and never reads events_statements_history_long.
    joins = f"""
    LEFT JOIN performance_schema.threads {thread} ON {thread}.THREAD_ID=e.{side}_THREAD_ID
    LEFT JOIN performance_schema.events_statements_current {current}
        ON {current}.THREAD_ID=e.{side}_THREAD_ID
    LEFT JOIN LATERAL (
        SELECT h.EVENT_ID,h.EVENT_NAME,h.DIGEST
        FROM performance_schema.events_statements_history h FORCE INDEX (PRIMARY)
        WHERE h.THREAD_ID=e.{side}_THREAD_ID AND h.EVENT_ID <= {event} AND h.END_EVENT_ID >= {event}
        ORDER BY h.EVENT_ID DESC LIMIT 1
    ) {history} ON TRUE"""
    return obj, joins


waiter, waiter_joins = endpoint("w")
blocker, blocker_joins = endpoint("b")
# Start at waiting edges (an idle server need not enumerate all held locks)
# and cap them before looking up per-thread statement histories. An
# ENGINE_LOCK_ID is an internal join key; it is never exported. A disappearing
# blocker record does not discard the edge, so identity fields may be null.
SNAPSHOT = f"""
WITH e AS (
  SELECT w.* FROM performance_schema.data_lock_waits w
  STRAIGHT_JOIN performance_schema.data_locks r FORCE INDEX (PRIMARY)
    ON r.ENGINE=w.ENGINE AND r.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
  WHERE r.OBJECT_SCHEMA=DATABASE() AND w.ENGINE='INNODB'
    AND NOT (w.REQUESTING_THREAD_ID <=> PS_CURRENT_THREAD_ID())
    AND NOT (w.BLOCKING_THREAD_ID <=> PS_CURRENT_THREAD_ID())
  LIMIT {LIMIT + 1}
)
SELECT /*+ MAX_EXECUTION_TIME(2000) */ JSON_OBJECT(
 'atMs',CAST(UNIX_TIMESTAMP(NOW(3))*1000 AS UNSIGNED),
 'waiter',{waiter},'blocker',{blocker})
FROM e
LEFT JOIN performance_schema.data_locks wl ON wl.ENGINE=e.ENGINE AND wl.ENGINE_LOCK_ID=e.REQUESTING_ENGINE_LOCK_ID
LEFT JOIN performance_schema.data_locks bl ON bl.ENGINE=e.ENGINE AND bl.ENGINE_LOCK_ID=e.BLOCKING_ENGINE_LOCK_ID
{waiter_joins}
{blocker_joins};
"""
FOOTER = f"SELECT CONCAT('{SENTINEL}',CAST(UNIX_TIMESTAMP(NOW(3))*1000 AS UNSIGNED));\n"


class MysqlError(Exception):
    def __init__(self, reason, code=None):
        super().__init__(reason)
        self.reason = reason
        self.code = code


class Client:
    def __init__(self, container, option_file):
        self.lines = queue.Queue()
        self.proc = subprocess.Popen(
            ["docker", "exec", "-i", "--", container, "sh", "-c", CLIENT, "mysql-lock-observer", option_file],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=1,
            text=True, encoding="utf-8", errors="replace",
        )
        self.reader = threading.Thread(target=self.collect, daemon=True)
        self.reader.start()

    def collect(self):
        try:
            for line in self.proc.stdout:
                self.lines.put(line.rstrip("\r\n"))
        finally:
            self.lines.put(None)

    def query(self, sql, timeout):
        deadline = time.perf_counter() + timeout
        try:
            self.proc.stdin.write(sql + FOOTER)
            self.proc.stdin.flush()
        except (OSError, ValueError):
            raise MysqlError("client_write_failed") from None
        rows = []
        while True:
            try:
                line = self.lines.get(timeout=max(0, deadline - time.perf_counter()))
            except queue.Empty:
                raise MysqlError("query_timeout") from None
            if line is None:
                raise MysqlError("client_disconnected")
            if line.startswith(SENTINEL):
                try:
                    return rows, int(line[len(SENTINEL):])
                except ValueError:
                    raise MysqlError("invalid_time_marker") from None
            if line.startswith("ERROR"):
                code = re.match(r"ERROR\s+(\d+)", line)
                raise MysqlError("mysql_error", int(code[1]) if code else None)
            try:
                row = json.loads(line)
                if not isinstance(row, dict) or len(rows) >= LIMIT + 1:
                    raise ValueError()
                rows.append(row)
            except ValueError:
                # Do not pass through stderr, warnings, credentials or SQL text.
                raise MysqlError("unexpected_client_output") from None

    def close(self):
        try:
            self.proc.stdin.close()
        except OSError:
            pass
        try:
            self.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.reader.join(timeout=1)
        self.proc.stdout.close()


def capture(args, emit):
    client = None
    completed = missed = 0
    ok = False
    stage = "preflight"
    try:
        client = Client(args.container, args.defaults_extra_file)
        caps, _ = client.query(CAPABILITIES, timeout=10)
        if len(caps) != 1:
            raise MysqlError("missing_capabilities")
        caps = caps[0]
        emit({"kind": "capabilities", **caps, "edgeLimit": LIMIT, "intervalSeconds": args.interval})
        if not caps["performanceSchema"] or not str(caps["version"]).startswith("8.4."):
            raise MysqlError("unsupported_server_or_performance_schema_disabled")
        # MySQL checks table access when preparing the very first real sample,
        # even if no InnoDB thread is waiting. No mutable setup is required.
        beginning = target = time.perf_counter()
        end = beginning + args.duration
        last_start = None
        while target < end:
            time.sleep(max(0, target - time.perf_counter()))
            sent = time.perf_counter()
            if sent >= end and completed:
                missed += max(0, math.ceil((end - target) / args.interval))
                break
            host_epoch = time.time_ns() // 1_000_000
            rows, db_end = client.query(SNAPSHOT, timeout=6)
            received = time.perf_counter()
            at = rows[0]["atMs"] if rows else db_end
            next_target = target + args.interval
            skipped = max(0, math.ceil((min(received, end) - next_target) / args.interval))
            missed += skipped
            emit({
                "kind": "sample",
                "atMs": at,
                "mysqlCompletedAtMs": db_end,
                "hostStartedAtMs": host_epoch,
                "queryElapsedMs": round((received - sent) * 1000, 2),
                "intervalGapMs": None if last_start is None else round((sent - last_start) * 1000, 2),
                "skippedIntervals": skipped,
                "truncated": len(rows) > LIMIT,
                "edges": [{"waiter": r["waiter"], "blocker": r["blocker"]} for r in rows[:LIMIT]],
            })
            completed += 1
            stage = "sampling"
            last_start, target = sent, next_target + skipped * args.interval
        ok = True
    except (MysqlError, OSError) as exc:
        emit({
            "kind": "error",
            "atMs": time.time_ns() // 1_000_000,
            "stage": stage,
            "reason": exc.reason if isinstance(exc, MysqlError) else "client_launch_or_io_failure",
            "mysqlErrorCode": getattr(exc, "code", None),
        })
    except KeyboardInterrupt:
        emit({"kind": "error", "atMs": time.time_ns() // 1_000_000, "stage": stage, "reason": "interrupted"})
    finally:
        if client:
            client.close()
        emit({"kind": "end", "ok": ok, "samples": completed, "skippedIntervals": missed,
              "atMs": time.time_ns() // 1_000_000})
    return ok


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--container", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--duration", type=float, required=True, help="Observation duration in seconds")
    parser.add_argument("--interval", type=float, required=True, help="Time between samples in seconds")
    parser.add_argument("--defaults-extra-file", default="", help="Existing mysql client option file inside the container")
    args = parser.parse_args()
    if not all(math.isfinite(v) and v > 0 for v in (args.interval, args.duration)):
        parser.error("duration and interval must be finite positive numbers")

    def stop(signum, frame):
        raise KeyboardInterrupt

    original_handler = signal.signal(signal.SIGTERM, stop)
    try:
        with args.output.open("x", encoding="utf-8", buffering=1) as f:
            def emit(row):
                print(json.dumps(row, ensure_ascii=True, allow_nan=False), file=f, flush=True)

            return 0 if capture(args, emit) else 1
    finally:
        signal.signal(signal.SIGTERM, original_handler)


if __name__ == "__main__":
    sys.exit(main())
