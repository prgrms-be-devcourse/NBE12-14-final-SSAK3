"""Run a 300-participant production measurement with one authenticated host.

ROOMS_300: six {roomId, joinCode, firstPollType[, runId]} objects, three of each first poll type.
QA_ROOM_TITLE_PREFIX: common title prefix of the designated test rooms.
QA_HOST_EMAIL and QA_HOST_PASSWORD: normal login of the owner of all six rooms.
Use --new-rooms to provision, audit and end dedicated rooms automatically.
When credentials are missing in this mode, an interactive terminal prompts for them.
"""
import argparse
import concurrent.futures as futures
from datetime import datetime, timezone, timedelta
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import queue
import re
import secrets
import shutil
import subprocess
import sys
import threading
import time

from production_poll_rooms import HostRoomSession, RoomError


HERE = Path(__file__).resolve().parent
BASE = HERE.parents[1] / "backend/build/reports/production-polls"
HOST = "www.re-act.site"
KINDS = ("GENERAL", "UNDERSTANDING")
KST = timezone(timedelta(hours=9))
MEASUREMENT_SECONDS = 60


class Stop(Exception):
    pass


def stamp(epoch=None):
    return datetime.fromtimestamp(time.time() if epoch is None else epoch, KST).isoformat(timespec="milliseconds")


def save(path, payload):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    temp.replace(path)


def read_config(env, *, browser_owner=False):
    try:
        rooms = json.loads(env.get("ROOMS_300", ""))
    except ValueError:
        raise Stop("ROOMS_300 must contain the six designated rooms") from None
    if not isinstance(rooms, list) or len(rooms) != 6:
        raise Stop("Exactly six designated rooms are required")
    for room in rooms:
        if (not isinstance(room, dict) or type(room.get("roomId")) is not int
                or not 0 < room["roomId"] <= 2**53 - 1
                or not isinstance(room.get("joinCode"), str)
                or not re.fullmatch(r"[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{12}", room["joinCode"])
                or room.get("firstPollType") not in KINDS):
            raise Stop("Invalid room ID, code, or first poll type")
    if (len({r["roomId"] for r in rooms}) != 6 or len({r["joinCode"] for r in rooms}) != 6
            or sum(r["firstPollType"] == "GENERAL" for r in rooms) != 3):
        raise Stop("Use six distinct rooms and codes and a 3:3 split of first poll types")
    if any("runId" in r for r in rooms):
        names = [r.get("runId") for r in rooms]
        if (any(not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9]{1,10}", name) for name in names)
                or len(set(names)) != 6):
            raise Stop("Supply six distinct alphanumeric run IDs of 1 to 10 characters, or omit every run ID")
    prefix = env.get("QA_ROOM_TITLE_PREFIX", "").strip()
    if not prefix or (not browser_owner and (not env.get("QA_HOST_EMAIL") or not env.get("QA_HOST_PASSWORD"))):
        raise Stop("Provide QA_ROOM_TITLE_PREFIX, QA_HOST_EMAIL and QA_HOST_PASSWORD")
    return sorted(rooms, key=lambda room: room["roomId"]), prefix


def clean_env():
    keys = {"PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "COMSPEC", "LOCALAPPDATA", "APPDATA", "USERPROFILE", "HOME"}
    return {k: v for k, v in os.environ.items() if k.upper() in keys} | {"K6_NO_USAGE_REPORT": "true"}


def probe(room, phase):
    number, code = room["roomId"], room["joinCode"]
    result = dict(roomId=number, phase=phase, atKst=stamp(), ok=False)
    start = time.monotonic()
    conn = HTTPSConnection(HOST, timeout=4)
    try:
        conn.request("GET", "/api/v1/public/rooms/" + code, headers={"Accept": "application/json"})
        response = conn.getresponse()
        result["http"] = response.status
        if response.status == 200:
            data = json.loads(response.read(65537))["data"]
            status = data.get("status")
            result["status"] = status if status in ("LIVE", "READY", "ENDED") else "UNKNOWN"
            result["idMatches"] = type(data.get("roomId")) is int and data["roomId"] == number
            result["canJoin"] = data.get("canJoin") is True
            result["ok"] = result["idMatches"] and result["canJoin"] and status == "LIVE"
    except Exception as exc:
        result["error"] = type(exc).__name__
    finally:
        conn.close()
    result["ms"] = round(1000 * (time.monotonic() - start))
    return result


class Worker:
    def __init__(self, k6, script, env, folder, events, label, markers):
        folder.mkdir()
        self.label = label
        self.folder = folder
        self.proc = subprocess.Popen(
            [k6, "run", "--quiet", "--no-color", "--address", "127.0.0.1:0", "--log-format", "raw",
             "--summary-export", str(folder / "summary.json"), str(HERE / script)],
            cwd=HERE, env=clean_env() | env, stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.records = []
        self.ready_vus = set()
        self.read_error = False
        self.started = stamp()
        self.ended = None

        def read():
            try:
                with self.proc.stdout, (folder / "k6.log").open("w", encoding="utf-8") as out:
                    for line in self.proc.stdout:
                        marker, _, raw = line.strip().partition(" ")
                        if marker not in markers:
                            continue
                        payload = json.loads(raw)
                        if not isinstance(payload, dict):
                            raise ValueError("Invalid k6 marker")
                        # These scripts emit identifiers of this trial and numeric timing/counter data only.
                        print(marker, json.dumps(payload, ensure_ascii=False, separators=(",", ":")), file=out, flush=True)
                        self.records.append((marker, payload))
                        if marker == "MAIN300_VU_READY":
                            self.ready_vus.add((payload.get("roomId"), payload.get("runId"), payload.get("vu"), payload.get("startAtMs")))
                        if marker == "MAIN300_HOST_READY":
                            events.put(payload)
            except (OSError, ValueError):
                self.read_error = True

        self.reader = threading.Thread(target=read)
        self.reader.start()

    def poll(self):
        code = self.proc.poll()
        if code is not None and self.ended is None:
            self.ended = stamp()
        return code


def stop_workers(workers):
    for worker in workers:
        if worker.proc.poll() is None:
            worker.proc.terminate()
    for worker in workers:
        try:
            worker.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            worker.proc.kill()
            worker.proc.wait()
        worker.poll()
        worker.reader.join()


def check_host(message, mode, wanted):
    ids = message.get("rooms")
    if (message.get("mode") != mode or not isinstance(ids, list) or len(ids) != 6
            or any(type(i) is not int for i in ids) or set(ids) != wanted):
        raise Stop("Host preflight did not verify the intended room set")


def wait_ready(worker, events, mode, ids, deadline):
    while time.monotonic() < deadline:
        try:
            message = events.get(timeout=.1)
        except queue.Empty:
            if worker.read_error or (worker.poll() is not None and not worker.reader.is_alive() and events.empty()):
                raise Stop(f"Host {mode} ended before readiness")
            continue
        check_host(message, mode, ids)
        return
    raise Stop(f"Host {mode} readiness timed out")


def summarize(worker, row, start):
    data = json.loads((worker.folder / "summary.json").read_text(encoding="utf-8-sig"))
    metrics = data["metrics"]
    vu = [p for name, p in worker.records if name == "MAIN300_VU_RESULT"]
    ready = [p for name, p in worker.records if name == "MAIN300_START"]
    expected = {"roomId": row["roomId"], "runId": row["runId"], "startAtMs": start}
    correct_ids = all(all(p.get(k) == v for k, v in expected.items()) for p in ready + vu)
    shape = (len(ready) == 1 and len(vu) == 50 and {p["vu"] for p in vu} == set(range(1, 51))
             and len({p["participantId"] for p in vu}) == 50 and all(p["passed"] is True for p in vu))
    row["vuResults"] = len(vu)
    row["chatP95Ms"] = metrics["chat_broadcast_duration"]["p(95)"]
    row["voteP95Ms"] = {t: metrics[f"vote_duration{{poll_type:{t}}}"]["p(95)"] for t in KINDS}
    row["passed"] = (worker.poll() == 0 and not worker.read_error and shape and correct_ids
                     and row["chatP95Ms"] <= 2500 and max(row["voteP95Ms"].values()) <= 1000
                     and metrics["checks"]["fails"] == 0 and metrics["http_req_failed"]["value"] == 0
                     and metrics["chat_sent"]["count"] == 600 and metrics["chat_received"]["count"] == 30000
                     and all(metrics[f"vote_success{{poll_type:{t}}}"]["count"] == 50 for t in KINDS))


class BrowserHostRecord:
    """Read only the local one-host k6 measurements for the designated QA plan."""
    def __init__(self, plan, rooms):
        self.plan = plan
        self.folder = plan.parent
        self.label = "naver-host"
        self.read_error = False
        data = json.loads(plan.read_text(encoding="utf-8-sig"))
        wanted = {(r["roomId"], r["runId"], r["firstPollType"]) for r in rooms}
        actual = {(r["roomId"], r["runId"], r["firstPollType"]) for r in data["rooms"]}
        if len(actual) != 6 or actual != wanted:
            raise Stop("The browser host and audience room plans differ")
        logs = list(self.folder.glob("browser-host-*.jsonl"))
        if not logs:
            raise Stop("The dedicated k6 host browser has not been started")
        self.log = max(logs, key=lambda p: p.stat().st_mtime_ns)
        if self.poll() is not None or not any(name == "MAIN300_BROWSER_OWNER" and row.get("matches") is True
                                              for name, row in self.records):
            raise Stop("A signed-in owner is required in the live k6 host browser")

    @property
    def records(self):
        with self.log.open(encoding="utf-8") as source:
            return [(row["event"], row) for line in source if line.endswith("\n") for row in [json.loads(line)]]

    def poll(self):
        results = [r for name, r in self.records if name == "MAIN300_HOST_RESULT"]
        return (0 if results[0]["passed"] else 99) if results else None

    def schedule(self, start, ids):
        if (self.folder / "schedule.json").exists():
            raise Stop("This browser host already has a schedule")
        save(self.folder / "schedule.json", {"state": "run", "startAtMs": start})
        until = time.monotonic() + 23
        while time.monotonic() < until:
            for name, row in self.records:
                if name == "MAIN300_HOST_READY":
                    check_host(row, "run", ids)
                    if row.get("startAtMs") != start:
                        raise Stop("Browser host acknowledged a different start time")
                    return
            if self.poll() is not None:
                raise Stop("Browser host ended before schedule acknowledgement")
            time.sleep(.2)
        raise Stop("Browser host did not acknowledge the schedule")


def run(config=None, folder=None, browser_plan=None):
    config = os.environ if config is None else config
    rooms, prefix = read_config(config, browser_owner=browser_plan is not None)
    ids = {r["roomId"] for r in rooms}
    k6 = shutil.which("k6")
    if not k6 or not all((HERE / f"production-polls-{role}.js").is_file() for role in ("host", "audience")):
        raise Stop("k6 and both workload scripts are required")
    token = secrets.token_hex(4)
    folder = folder or BASE / (datetime.now(KST).strftime("%Y%m%d-%H%M%S-") + token)
    folder.mkdir(parents=True, exist_ok=False)
    rows = {r["roomId"]: dict(roomId=r["roomId"], firstPollType=r["firstPollType"],
                              runId=r.get("runId", f"p{token}{i}")) for i, r in enumerate(rooms)}
    plan = folder / "host-plan.json"
    save(plan, dict(titlePrefix=prefix, rooms=list(rows.values())))
    browser_host = BrowserHostRecord(browser_plan, rooms) if browser_plan else None
    host_env = {} if browser_host else {k: config[k] for k in ("QA_HOST_EMAIL", "QA_HOST_PASSWORD")}
    host_env["HOST_PLAN_FILE"] = plan.as_posix()
    events, workers, audience, claims = queue.Queue(), [], [], []
    meta = dict(stage="six-rooms-300", startedKst=stamp(), vusPerRoom=50, messagesPerVu=12, intervalSeconds=5,
                rooms=list(rows.values()), probes=[], passed=False)
    pool = futures.ThreadPoolExecutor(max_workers=6)
    start = None
    host = None

    def host_job(mode):
        env = host_env | {"HOST_MODE": mode}
        if start:
            env["START_AT_MS"] = str(start)
        worker = Worker(k6, "production-polls-host.js", env, folder / ("host-" + mode), events, mode,
                        {"MAIN300_HOST_READY", "MAIN300_HOST_POLL", "MAIN300_HOST_RESULT", "MAIN300_HOST_ERROR"})
        workers.append(worker)
        return worker

    def probes(phase):
        return {pool.submit(probe, r, phase) for r in rooms}

    def accept(future):
        result = future.result()
        meta["probes"].append(result)
        if not result["ok"]:
            raise Stop(f"Room {result['roomId']} {result['phase']} probe failed")

    print("Output:", folder, flush=True)
    try:
        for future in futures.as_completed(probes("before")):
            accept(future)
        if not browser_host:
            preflight = host_job("preflight")
            wait_ready(preflight, events, "preflight", ids, time.monotonic() + 45)
            if preflight.proc.wait(timeout=10) != 0:
                raise Stop("Host preflight failed")
            preflight.reader.join()
            preflight_results = [r for m, r in preflight.records if m == "MAIN300_HOST_RESULT"]
            if (preflight.read_error or len(preflight_results) != 1
                    or preflight_results[0].get("mode") != "preflight" or preflight_results[0].get("passed") is not True):
                raise Stop("Could not verify host preflight log")
        claim_dir = BASE / "used-rooms"
        claim_dir.mkdir(exist_ok=True)
        for number in sorted(ids):
            path = claim_dir / str(number)
            try:
                with path.open("x", encoding="ascii") as claim:
                    claim.write(folder.name)
            except FileExistsError:
                raise Stop(f"Room {number} has already been reserved for a measurement") from None
            claims.append(path)
        start = time.time_ns() // 1_000_000 + 45000
        meta.update(startAtMs=start, startAtKst=stamp(start / 1000))
        save(folder / "meta.json", meta)
        print(f"Start: {meta['startAtKst']} ({start})", flush=True)
        deadline = time.monotonic() + 150
        if browser_host:
            host = browser_host
            host.schedule(start, ids)
        else:
            host = host_job("run")
            wait_ready(host, events, "run", ids, time.monotonic() + 23)
        if host.poll() is not None:
            raise Stop("Host schedule stopped before audience launch")
        for slot, room in enumerate(rooms):
            row = rows[room["roomId"]]
            env = dict(JOIN_CODE=room["joinCode"], RUN_ID=row["runId"], EXPECTED_ROOM_ID=str(room["roomId"]),
                       ROOM_SLOT=str(slot), FIRST_POLL_TYPE=row["firstPollType"], START_AT_MS=str(start))
            worker = Worker(k6, "production-polls-audience.js", env, folder / row["runId"], events,
                            row["runId"], {"MAIN300_START", "MAIN300_VU_READY", "MAIN300_VU_RESULT"})
            if not audience:
                meta["audienceStartedKst"] = stamp()
            audience.append((worker, row))
            workers.append(worker)
        pending, next_probe = set(), time.monotonic() + 11
        expected_ready = {
            row["roomId"]: {(row["roomId"], row["runId"], vu, start) for vu in range(1, 51)}
            for row in rows.values()
        }
        checked_ready = False
        while True:
            if not checked_ready and time.time() >= start / 1000:
                if any(w.ready_vus != expected_ready[row["roomId"]] for w, row in audience):
                    raise Stop("All 300 audience subscriptions were not ready by the shared start")
                checked_ready = True
                meta["readyParticipants"] = 300
            for f in tuple(pending):
                if f.done():
                    pending.remove(f)
                    accept(f)
            for worker in [host] + [w for w, _ in audience]:
                code = worker.poll()
                if worker.read_error:
                    raise Stop(f"Invalid results from {worker.label}")
                if code not in (None, 0) and not (code == 99 and time.time() >= start / 1000 + MEASUREMENT_SECONDS):
                    raise Stop(f"{worker.label} failed with exit code {code}")
            if host.poll() is not None and all(w.poll() is not None for w, _ in audience):
                for f in futures.as_completed(pending):
                    accept(f)
                break
            now = time.monotonic()
            if now >= deadline:
                raise Stop("150-second campaign deadline exceeded")
            if now >= next_probe and not pending:
                pending = probes("during")
                next_probe = now + 11
                save(folder / "meta.json", meta)
            time.sleep(.15)
        for f in futures.as_completed(probes("after")):
            accept(f)
    except BaseException as exc:
        meta["stopped"] = str(exc) if isinstance(exc, Stop) else type(exc).__name__
    finally:
        if browser_host and browser_host.poll() is None:
            save(browser_host.folder / "schedule.json", {"state": "stop"})
        stop_workers(workers)
        pool.shutdown(wait=True)
        if not audience:
            for path in claims:
                path.unlink(missing_ok=True)
        for worker, row in audience:
            row.update(exit=worker.poll(), startedKst=worker.started, endedKst=worker.ended)
            try:
                summarize(worker, row, start)
            except (OSError, KeyError, ValueError, TypeError) as exc:
                row.update(passed=False, summaryError=type(exc).__name__)
        if host:
            meta["hostExit"] = host.poll()
            final = [p for marker, p in host.records if marker == "MAIN300_HOST_RESULT"]
            meta["hostPassed"] = bool(host.poll() == 0 and not host.read_error and len(final) == 1
                                      and final[0].get("passed") is True and final[0].get("startAtMs") == start
                                      and final[0].get("created") == 12 and final[0].get("verified") == 12)
        meta["endedKst"] = stamp()
        meta["passed"] = ("stopped" not in meta and meta.get("hostPassed") is True
                          and all(r.get("passed") is True for r in rows.values()))
        save(folder / "meta.json", meta)
    print("Passed:", meta["passed"], flush=True)
    return 0 if meta["passed"] else 1


def run_new_rooms(email, password, before_load=None):
    if not shutil.which("k6"):
        raise Stop("k6 executable missing")
    tag = datetime.now(KST).strftime("%Y%m%d-%H%M%S") + "-" + secrets.token_hex(3)
    prefix = f"[운영 QA {tag}] 300명 채팅·투표"
    folder = BASE / tag
    host = HostRoomSession(email, password)
    audit = None
    try:
        rooms = host.prepare(prefix)
        print("Prepared rooms:", ", ".join(str(r["roomId"]) for r in rooms), flush=True)
        if before_load:
            before_load()
        status = run({"QA_HOST_EMAIL": email, "QA_HOST_PASSWORD": password,
                      "QA_ROOM_TITLE_PREFIX": prefix, "ROOMS_300": json.dumps(rooms)}, folder)
        audit = host.audit()
    finally:
        try:
            cleanup = host.finish()
            folder.mkdir(parents=True, exist_ok=True)
            save(folder / "room-audit.json", {"audit": audit, "cleanup": cleanup})
        finally:
            host.logout()
    complete = len(cleanup) == 6 and all(row.get("status") == "ENDED" for row in cleanup)
    return 0 if status == 0 and audit and audit["ok"] and complete else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--new-rooms", action="store_true",
                        help="Create six dedicated rooms, run the workload, audit storage and end the rooms.")
    parser.add_argument("--naver-host-plan", type=Path,
                        help="Existing-room plan opened by the dedicated Naver k6 host browser.")
    args = parser.parse_args()
    if args.naver_host_plan:
        if args.new_rooms:
            parser.error("The Naver host uses existing designated rooms")
        return run(browser_plan=args.naver_host_plan.resolve(strict=True))
    if not args.new_rooms:
        return run()
    email = os.environ.get("QA_HOST_EMAIL")
    password = os.environ.get("QA_HOST_PASSWORD")
    if not email or not password:
        if not sys.stdin.isatty():
            raise Stop("An interactive terminal or dedicated QA host credentials are required")
        from getpass import getpass
        email = email or input("RE:ACT QA host email: ").strip()
        password = password or getpass("RE:ACT QA host password: ")
    return run_new_rooms(email, password)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (Stop, RoomError) as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(2)
