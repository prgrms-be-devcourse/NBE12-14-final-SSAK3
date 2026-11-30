"""Prepare the isolated mixed workload and validate each persisted room against the client scenario."""

import argparse
import json
import subprocess
import sys
import tempfile
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, ProxyHandler, Request, build_opener

import report_fixture
from stt_fixture import isolated_stack, prepare_room, private_open


def api(opener, path, *, method="GET", body=None, headers=None):
    headers = dict(headers or {})
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(report_fixture.API + path, data=None if body is None else json.dumps(body).encode(),
                      method=method, headers=headers)
    with opener.open(request, timeout=15) as response:
        return json.load(response)["data"]


def prepare(args):
    if not 1 <= args.audience <= 50 or args.rooms < 1 or args.report_rooms < 1:
        raise ValueError("Expected at least one room and 1 to 50 participants per room.")
    with open(args.fixture, "x", encoding="utf-8", opener=private_open) as out:
        rooms = [prepare_room() for _ in range(args.rooms)]
        ids = ",".join(str(int(r["roomId"])) for r in rooms)
        codes = dict(json.loads(row) for row in report_fixture.query(
            f"SELECT JSON_ARRAY(id,join_code) FROM lecture_rooms WHERE id IN ({ids});"))
        for room in rooms:
            room["joinCode"] = codes[room["roomId"]]
        reports = []
        if args.variant == "B":
            # Existing report fixtures include the analyzed audience evidence required to call the provider.
            with tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "reports.json"
                report_fixture.prepare(path, args.report_rooms)
                reports = json.loads(path.read_text(encoding="utf-8"))["rooms"]
        json.dump({"variant": args.variant, "rooms": rooms, "audiencePerRoom": args.audience,
                   "reportRooms": reports, "scale": args.scale}, out)


def end_report_room(room):
    opener = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))
    csrf = api(opener, "/auth/csrf")
    credentials = {"email": room["email"], "password": room["password"]}
    logged = api(opener, "/auth/login", method="POST", body=credentials, headers={csrf["headerName"]: csrf["token"]})
    if logged["email"] != room["email"] or not logged["authenticated"]:
        raise ValueError("Report host login did not match its fixture.")
    csrf = api(opener, "/auth/csrf")
    ended = api(opener, f"/rooms/{room['roomId']}/end", method="POST", headers={csrf["headerName"]: csrf["token"]})
    if ended["roomId"] != room["roomId"] or ended["status"] != "ENDED":
        raise ValueError("Report room did not end.")


def verify_votes(room, poll_rows, option_rows, votes, participants, audience, expected_type):
    if len(poll_rows) != 1 or poll_rows[0][1] != expected_type or len(option_rows) != 3:
        return False
    poll_id = poll_rows[0][0]
    options = [oid for order, oid in sorted(option_rows)]
    voters = min(40, audience)
    expected_votes = [(f"mix-{i}", options[i % len(options)]) for i in range(voters)]
    actual_votes = [(participants.get(pid), oid) for pid, oid in votes]
    if Counter(actual_votes) != Counter(expected_votes):
        return False
    counts = Counter(oid for _, oid in expected_votes)
    cookie = "; ".join(f"{k}={v}" for k, v in room["cookies"].items())
    results = api(build_opener(ProxyHandler({})), f"/rooms/{room['roomId']}/polls/{poll_id}/results",
                  headers={"Cookie": cookie})
    return (results["pollId"] == poll_id and results["type"] == expected_type
            and results["totalParticipants"] == audience and results["respondedParticipants"] == voters
            and results["unrespondedParticipants"] == audience - voters
            and {o["optionId"]: o["count"] for o in results["options"]} == {oid: counts[oid] for oid in options})


def database_records(rooms):
    ids = ",".join(str(int(room["roomId"])) for room in rooms)
    statements = [
        f"""SELECT JSON_ARRAY(r.id,'room',r.status,u.email,s.id,s.start_key,s.status)
            FROM lecture_rooms r JOIN users u ON u.id=r.host_user_id
            LEFT JOIN stt_sessions s ON s.lecture_room_id=r.id WHERE r.id IN ({ids})""",
        f"""SELECT JSON_ARRAY(s.lecture_room_id,'stt',g.stt_session_id,g.segment_key,g.transcript)
            FROM stt_segments g JOIN stt_sessions s ON s.id=g.stt_session_id WHERE s.lecture_room_id IN ({ids})""",
        f"""SELECT JSON_ARRAY(lecture_room_id,'participants',id,nickname)
            FROM lecture_participants WHERE lecture_room_id IN ({ids})""",
        f"""SELECT JSON_ARRAY(lecture_room_id,'chat',participant_id,content)
            FROM chat_messages WHERE lecture_room_id IN ({ids})""",
        f"""SELECT JSON_ARRAY(lecture_room_id,'poll',id,type) FROM polls WHERE lecture_room_id IN ({ids})""",
        f"""SELECT JSON_ARRAY(p.lecture_room_id,'option',o.display_order,o.id) FROM poll_options o
            JOIN polls p ON p.id=o.poll_id WHERE p.lecture_room_id IN ({ids})""",
        f"""SELECT JSON_ARRAY(p.lecture_room_id,'vote',v.participant_id,v.poll_option_id) FROM poll_responses v
            JOIN polls p ON p.id=v.poll_id WHERE p.lecture_room_id IN ({ids})""",
    ]
    records = {room["roomId"]: defaultdict(list) for room in rooms}
    for row in report_fixture.query(";\n".join(statements) + ";"):
        room_id, name, *data = json.loads(row)
        records[room_id][name].append(data)
    return records


def verify_room(room, audience, data, expected_type, receipts=None):
    rid, sid = room["roomId"], room["sessionId"]
    checks = {"session": data["room"] == [["LIVE", room["email"], sid, room["startKey"], "RECORDING"]]}
    participants = dict(data["participants"])
    checks["participants"] = Counter(participants.values()) == Counter(f"mix-{i}" for i in range(audience))
    expected_keys = [f"mix-stt-{rid}-{i}" for i in range(1, 13)]
    checks["stt"] = Counter(tuple(s) for s in data["stt"]) == Counter((sid, key, key) for key in expected_keys)
    received = []
    for pid, content in data["chat"]:
        prefix, _, timestamp = content.rpartition("|")
        received.append((participants.get(pid), prefix if timestamp.isascii() and timestamp.isdecimal() else None))
    expected = [(f"mix-{i}", f"mix-chat|{rid}|{i}|{seq}") for i in range(min(10, audience)) for seq in range(1, 7)]
    checks["chat"] = Counter(received) == Counter(expected)
    checks["poll"] = verify_votes(room, data["poll"], data["option"], data["vote"], participants, audience, expected_type)
    stored_keys = Counter(key for stored_session, key, _ in data["stt"] if stored_session == sid)
    delivered = {}
    if receipts is not None:
        receipt = receipts.get(rid)
        acknowledged = receipt["sttKeys"] if receipt else []
        absent = sorted(set(acknowledged) - stored_keys.keys())
        checks["receipts"] = bool(receipt) and Counter(acknowledged) == Counter(expected_keys) and not absent
        delivered = {"receiptsPresent": bool(receipt), "sttAcknowledged": len(acknowledged),
                     "acknowledgedButMissingSttKeys": absent if receipt else None,
                     "storedWithoutAcknowledgement": sorted(stored_keys.keys() - set(acknowledged)) if receipt else None,
                     "voteHttpFailures": receipt["voteFailures"] if receipt else None}
    return {"roomId": rid, "participants": len(participants), "sttSegments": len(data["stt"]),
            "missingSttKeys": sorted(set(expected_keys) - stored_keys.keys()),
            "duplicateSttKeys": sorted(key for key, count in stored_keys.items() if count > 1),
            **delivered,
            "chatMessages": len(data["chat"]), "votes": len(data["vote"]),
            "failedChecks": [name for name, ok in checks.items() if not ok]}


def verify_reports(reports):
    expected = {int(room["roomId"]) for room in reports}
    # A fresh environment contains only the four measured rooms plus the two B report rooms.
    # Poll after release so DB commit and HTTP response delivery need not race verification.
    deadline = time.monotonic() + 30
    while True:
        rows = [json.loads(row) for row in report_fixture.query(
            """SELECT JSON_ARRAY(p.lecture_room_id,p.status,r.status,
                      TIMESTAMPDIFF(SECOND,'1970-01-01 09:00:00',p.generated_at)*1000)
               FROM lecture_reports p JOIN lecture_rooms r ON r.id=p.lecture_room_id;""")]
        if (set(row[0] for row in rows) == expected and all(row[1] == "COMPLETED" for row in rows)
                or any(row[1] == "FAILED" for row in rows) or time.monotonic() >= deadline):
            break
        time.sleep(0.5)
    with build_opener(ProxyHandler({})).open(report_fixture.STATS, timeout=5) as response:
        stats = json.load(response)
    completed_at = {rid: timestamp for rid, status, room_status, timestamp in rows
                    if (status, room_status) == ("COMPLETED", "ENDED") and timestamp is not None}
    completed = list(completed_at)
    calls = {int(rid): count for rid, count in stats["byRoom"].items()}
    ok = (len(rows) == len(expected) and Counter(completed) == Counter(expected)
          and calls == {rid: 1 for rid in expected} and stats["requests"] == len(expected))
    return {"expectedRooms": sorted(expected), "completedRooms": sorted(completed),
            "completedAtMs": completed_at, "providerCalls": calls, "ok": ok}


def verify(manifest, output, receipt_path=None):
    rooms, audience = manifest["rooms"], manifest["audiencePerRoom"]
    receipts = None
    if receipt_path is not None:
        rows = json.loads(receipt_path.read_bytes())
        receipts = {row["roomId"]: row for row in rows}
        if len(rows) != len(receipts) or not receipts.keys() <= {r["roomId"] for r in rooms}:
            raise ValueError("Unexpected room IDs in STT acknowledgements")
    data = database_records(rooms)
    result = [verify_room(room, audience, data[room["roomId"]],
                          "GENERAL" if i < (len(rooms) + 1) // 2 else "UNDERSTANDING", receipts)
              for i, room in enumerate(rooms)]
    reports = verify_reports(manifest["reportRooms"])
    failures = [room for room in result if room["failedChecks"]]
    summary = {"verified": len(result) - len(failures), "rooms": result, "reports": reports,
               "failures": failures + ([] if reports["ok"] else [{"failedChecks": ["reports"]}])}
    output.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return not summary["failures"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    cli = parser.add_subparsers(dest="action", required=True)
    seed = cli.add_parser("prepare")
    seed.add_argument("--variant", choices=["A", "B"], required=True)
    seed.add_argument("--audience", type=int, required=True)
    seed.add_argument("--rooms", type=int, default=4)
    seed.add_argument("--report-rooms", type=int, default=2)
    seed.add_argument("--scale", action="store_true", help="One event-driven k6 VU per room")
    start = cli.add_parser("start-reports")
    check = cli.add_parser("verify")
    check.add_argument("--output", type=Path, required=True)
    check.add_argument("--receipts", type=Path)
    for command in (seed, start, check):
        command.add_argument("--fixture", type=Path, required=True)
    args = parser.parse_args()
    isolated_stack()
    if args.action == "prepare":
        prepare(args)
        return 0
    manifest = json.loads(args.fixture.read_text(encoding="utf-8"))
    if args.action == "start-reports":
        with ThreadPoolExecutor(max_workers=2) as workers:
            list(workers.map(end_report_room, manifest["reportRooms"]))
        return 0
    return 0 if verify(manifest, args.output, args.receipts) else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except HTTPError as error:
        sys.exit(f"Mixed fixture API returned HTTP {error.code}.")
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
