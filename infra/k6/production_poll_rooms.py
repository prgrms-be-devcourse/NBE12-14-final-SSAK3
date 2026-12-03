"""Host-side lifecycle and read-only verification for the six-room poll rehearsal."""

import json
import re
from collections import Counter
from http.client import HTTPException
from http.cookiejar import CookieJar
from secrets import token_hex
from urllib.error import HTTPError, URLError
from urllib.request import HTTPCookieProcessor, HTTPRedirectHandler, ProxyHandler, Request, build_opener


API = "https://www.re-act.site/api/v1"
POLL_TYPES = ("GENERAL", "UNDERSTANDING")


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class RoomError(RuntimeError):
    pass


def _chat_summary(messages, run_id):
    pattern = re.compile(rf"k6-{re.escape(run_id)}\|([1-9][0-9]?)\|([1-9][0-9]?)\|([1-9][0-9]{{12}})")
    expected = {(vu, seq) for vu in range(1, 51) for seq in range(1, 13)}
    counts, authors, ids = Counter(), {}, set()
    invalid = 0
    for message in messages:
        sender = message.get("sender") or {}
        match = pattern.fullmatch(message.get("content") or "")
        if not match:
            invalid += 1
            continue
        vu, seq = map(int, match.groups()[:2])
        key = (vu, seq)
        mid, pid = message["messageId"], sender.get("id")
        if (key not in expected or type(mid) is not int or mid < 1 or mid in ids
                or type(pid) is not int or pid < 1 or sender.get("type") != "PARTICIPANT"
                or sender.get("name") != f"k6-{run_id}-{vu}" or authors.setdefault(vu, pid) != pid):
            invalid += 1
        ids.add(mid)
        counts[key] += 1
    missing = len(expected - counts.keys())
    duplicates = sum(n - 1 for n in counts.values())
    senders = len(set(authors.values()))
    return {"rows": len(messages), "uniqueMessageIds": len(ids), "uniqueSenders": senders,
            "missingSequences": missing, "duplicateSequences": duplicates, "invalidRows": invalid,
            "ok": len(messages) == 600 and len(ids) == 600 and senders == 50
                  and not (missing or duplicates or invalid)}


class HostRoomSession:
    """Pass the QA_HOST_EMAIL and QA_HOST_PASSWORD values supplied by the caller."""

    def __init__(self, email, password):
        if not email or not password:
            raise ValueError("Dedicated QA host credentials are required")
        self._owned = {}
        self._prepared = False
        self._http = build_opener(ProxyHandler({}), _NoRedirect(), HTTPCookieProcessor(CookieJar()))
        self._token = self._csrf()
        result = self._request("/auth/login", method="POST", body={"email": email, "password": password})
        if result.get("authenticated") is not True or result.get("email", "").casefold() != email.strip().casefold():
            raise RoomError("Dedicated QA host login could not be verified")
        self._token = self._csrf()

    def _csrf(self):
        result = self._request("/auth/csrf")
        if result.get("headerName") != "X-CSRF-TOKEN" or not isinstance(result.get("token"), str) or not result["token"]:
            raise RoomError("CSRF response could not be verified")
        return result["token"]

    def _request(self, path, *, method="GET", body=None, status=200):
        headers = {"Accept": "application/json", "X-Chat-Role": "HOST"}
        data = None
        if method == "POST":
            headers["X-CSRF-TOKEN"] = self._token
            if body is not None:
                data = json.dumps(body).encode()
                headers["Content-Type"] = "application/json"
        req = Request(API + path, method=method, headers=headers, data=data)
        try:
            with self._http.open(req, timeout=10) as response:
                if response.status != status:
                    raise RoomError(f"{method} {path} unexpected HTTP {response.status}")
                return None if status == 204 else json.load(response)["data"]
        except HTTPError as error:
            with error:
                try:
                    code = json.load(error).get("code")
                except (ValueError, AttributeError, OSError, HTTPException):
                    code = None
            known = code in ("HOST_LIVE_ROOM_LIMIT_EXCEEDED", "INVALID_ROOM_STATUS", "FORBIDDEN", "UNAUTHENTICATED")
            raise RoomError(f"{method} {path} HTTP {error.code}" + (f" {code}" if known else "")) from None
        except (URLError, OSError, HTTPException, ValueError, KeyError, TypeError) as error:
            raise RoomError(f"{method} {path} response unavailable ({type(error).__name__})") from None

    def logout(self):
        self._request("/auth/logout", method="POST", status=204)

    def _detail(self, room_id):
        detail = self._request(f"/rooms/{room_id}")
        if detail.get("roomId") != room_id or detail.get("title") != self._owned[room_id]["title"]:
            raise RoomError(f"Owned room {room_id} identity mismatch")
        return detail

    def prepare(self, prefix):
        if self._prepared or not isinstance(prefix, str) or not 1 <= len(prefix.strip()) <= 190 or prefix != prefix.strip():
            raise ValueError("A fresh session and a short nonempty title prefix are required")
        self._prepared = True
        nonce = token_hex(4)
        prepared = []
        try:
            for index in range(1, 7):
                run_id = f"{nonce}{index}"
                title = f"{prefix} {run_id}"
                room = self._request("/rooms", method="POST", body={"title": title}, status=201)
                rid = room.get("roomId")
                if type(rid) is not int or rid <= 0 or rid in self._owned or room.get("title") != title:
                    raise RoomError("Created room identity could not be verified")
                poll_type = POLL_TYPES[0 if index <= 3 else 1]
                self._owned[rid] = {"title": title, "runId": run_id, "firstPollType": poll_type}
                detail = self._detail(rid)
                if detail["status"] != "READY" or not detail.get("joinCode") or detail["joinCode"] != room.get("joinCode"):
                    raise RoomError(f"Room {rid} readiness could not be verified")
                self._request(f"/rooms/{rid}/start", method="POST")
                if self._detail(rid).get("status") != "LIVE":
                    raise RoomError(f"Room {rid} did not start")
                prepared.append({"roomId": rid, "joinCode": detail["joinCode"], "runId": run_id, "firstPollType": poll_type})
        except BaseException:
            self.finish()
            raise
        return prepared

    def finish(self):
        result = []
        for rid in self._owned:
            stage = "inspect"
            try:
                detail = self._detail(rid)
                if detail["status"] == "LIVE":
                    stage = "end"
                    try:
                        self._request(f"/rooms/{rid}/end", method="POST")
                    except RoomError:
                        # A lost reply can still have committed the end. Reread without repeating the write.
                        if self._detail(rid).get("status") != "ENDED":
                            raise
                    detail = self._detail(rid)
                result.append({"roomId": rid, "status": detail["status"], "stage": stage,
                               "ok": detail["status"] in ("READY", "ENDED"), "endedAt": detail.get("endedAt")})
            except (RoomError, KeyError) as error:
                result.append({"roomId": rid, "status": "UNKNOWN", "stage": stage, "ok": False, "error": str(error)})
        return result

    def _messages(self, rid):
        items, cursors = [], set()
        cursor = None
        while True:
            suffix = "" if cursor is None else f"&cursor={cursor}"
            page = self._request(f"/rooms/{rid}/messages?size=100{suffix}")
            items.extend(page["messages"])
            if not page["hasNext"]:
                return items
            cursor = page.get("nextCursor")
            if type(cursor) is not int or cursor <= 0 or cursor in cursors or not page["messages"]:
                raise RoomError(f"Invalid chat history pagination for room {rid}")
            cursors.add(cursor)

    def _polls(self, rid, expected):
        polls = self._request(f"/rooms/{rid}/polls")["polls"]
        results = []
        for poll in polls:
            pid, kind = poll["pollId"], poll["type"]
            if type(pid) is not int or pid <= 0 or poll.get("roomId") != rid:
                raise RoomError(f"Poll identity mismatch for room {rid}")
            result = self._request(f"/rooms/{rid}/polls/{pid}/results")
            option_ids = [option["optionId"] for option in sorted(poll["options"], key=lambda option: option["displayOrder"])]
            counts = {option["optionId"]: option["count"] for option in result["options"]}
            ordered_counts = [counts.get(oid) for oid in option_ids]
            valid = (poll["question"].startswith(f"[QA {expected['runId']}] ")
                     and kind in POLL_TYPES and result.get("type") == kind and result.get("pollId") == pid
                     and poll["status"] == result["status"] == "CLOSED" and result["totalParticipants"] == 50
                     and result["respondedParticipants"] == 50 and result["unrespondedParticipants"] == 0
                     and len(option_ids) == len(set(option_ids)) == len(result["options"]) == 3
                     and ordered_counts == [17, 17, 16])
            results.append({"pollId": pid, "type": kind, "status": result["status"], "createdAt": poll.get("createdAt"),
                            "closedAt": poll.get("closedAt"), "responded": result["respondedParticipants"],
                            "optionCounts": ordered_counts, "ok": valid})
        results.sort(key=lambda item: item["pollId"])
        order = [p["type"] for p in results]
        return {"polls": results, "ok": len(results) == 2 and set(order) == set(POLL_TYPES)
                and order[0] == expected["firstPollType"] and all(p["ok"] for p in results)}

    def audit(self):
        rooms = []
        for rid, expected in self._owned.items():
            item = {"roomId": rid, "runId": expected["runId"], "ok": False}
            try:
                detail = self._detail(rid)
                item.update(status=detail["status"], startedAt=detail.get("startedAt"), endedAt=detail.get("endedAt"))
                item["chat"] = _chat_summary(self._messages(rid), expected["runId"])
                item["voting"] = self._polls(rid, expected)
                item["ok"] = item["chat"]["ok"] and item["voting"]["ok"]
            except (RoomError, KeyError, TypeError, ValueError) as error:
                item["error"] = str(error) if isinstance(error, RoomError) else "Invalid history response"
            rooms.append(item)
        return {"rooms": rooms, "ok": len(rooms) == 6 and all(room["ok"] for room in rooms)}
