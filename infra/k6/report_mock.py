"""Loopback Responses API fixture with synchronous and background generation."""

import argparse
import base64
import hmac
import json
import secrets
import time
import uuid
from collections import Counter
from http.client import HTTPConnection, HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Lock, Thread


def make_draft(model_input):
    chats = [record for record in model_input["evidenceRecords"] if record["type"] == "CHAT_MESSAGE"]
    if not chats:
        raise ValueError("The fixture must contain an in-window audience chat.")
    first = chats[0]
    interest = {
        "text": "부하 테스트용 청중 의견",
        "evidence": [{"type": "CHAT_MESSAGE", "id": first["id"]}],
        "relatedWindows": first["relatedWindows"],
        "perspectives": [],
    }
    return {
        "overview": {"mainInterests": [interest], "reviewPoints": [], "suggestions": []},
        "followUp": {"reviewedChatIds": [chat["id"] for chat in chats], "groups": []},
    }


class ReportMock(ThreadingHTTPServer):
    def __init__(self, port, delay_ms, quiet=False, *, gated=False, background=False):
        super().__init__(("127.0.0.1", port), Handler)
        self.delay_seconds = delay_ms / 1000
        self.quiet = quiet
        self.lock = Lock()
        self.requests = 0
        self.by_room = Counter()
        self.gate = Event() if gated else None
        self.intervals = {}
        self.background = background
        self.signing_key = secrets.token_bytes(32)
        self.backend_port = None
        self.resources = {}
        self.webhooks_sent = self.webhooks_failed = 0
        self.stopping = Event()
        self.jobs = []

    @property
    def webhook_secret(self):
        return "whsec_" + base64.b64encode(self.signing_key).decode("ascii")

    def record_request(self, room_id):
        with self.lock:
            self.requests += 1
            if room_id is not None:
                self.by_room[room_id] += 1
            return self.requests

    def stats(self):
        with self.lock:
            intervals = {room: [sample.copy() for sample in samples] for room, samples in self.intervals.items()}
            return {"requests": self.requests, "byRoom": dict(self.by_room), "intervals": intervals,
                    "webhooksSent": self.webhooks_sent, "webhooksFailed": self.webhooks_failed,
                    "activeRooms": [room for room, samples in intervals.items() if any(s["endMs"] is None for s in samples)]}

    def begin(self, room_id):
        sample = {"startMs": time.time_ns() // 1_000_000, "endMs": None}
        with self.lock:
            self.intervals.setdefault(room_id, []).append(sample)
        return sample

    def wait_for_result(self):
        if self.gate is None:
            return not self.stopping.wait(self.delay_seconds)
        return self.gate.wait(timeout=110) and not self.stopping.is_set()

    def admit(self, room_id, response, draft):
        sample = self.begin(room_id)
        with self.lock:
            self.resources[response["id"]] = response
        def complete():
            ok = self.wait_for_result()
            with self.lock:
                sample["endMs"] = time.time_ns() // 1_000_000
                self.resources[response["id"]] = {**response, **draft} if ok else {**response, "status": "failed"}
            if ok:
                self.notify_completion(response["id"], sample)
        job = Thread(target=complete, daemon=True)
        with self.lock:
            self.jobs.append(job)
            job.start()

    def notify_completion(self, response_id, sample):
        body = json.dumps({"type": "response.completed", "data": {"id": response_id}}).encode()
        event_id, timestamp = "evt_" + uuid.uuid4().hex, str(int(time.time()))
        signed = f"{event_id}.{timestamp}.".encode() + body
        signature = base64.b64encode(hmac.digest(self.signing_key, signed, "sha256")).decode("ascii")
        client = HTTPConnection("127.0.0.1", self.backend_port, timeout=5)
        try:
            client.request("POST", "/api/v1/webhooks/openai", body, {
                "Content-Type": "application/json", "webhook-id": event_id, "webhook-timestamp": timestamp,
                "webhook-signature": "v1," + signature})
            with client.getresponse() as receipt:
                accepted = receipt.status == 204
        except (HTTPException, OSError):
            accepted = False
        finally:
            client.close()
        with self.lock:
            if accepted:
                self.webhooks_sent += 1
                sample["webhookAcceptedMs"] = time.time_ns() // 1_000_000
            else:
                self.webhooks_failed += 1

    def server_close(self):
        self.stopping.set()
        if self.gate is not None:
            self.gate.set()
        super().server_close()
        for job in self.jobs:
            job.join()


class Handler(BaseHTTPRequestHandler):
    def log_request(self, code="-", size="-"):
        if not self.server.quiet or code != 200:
            super().log_request(code, size)

    def send_json(self, status, data):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/stats":
            self.send_json(200, self.server.stats())
            return
        self.serve_resource(delete=False)

    def do_DELETE(self):
        self.serve_resource(delete=True)

    def serve_resource(self, delete):
        prefix = "/v1/responses/"
        if not self.path.startswith(prefix):
            self.send_error(404)
            return
        response_id = self.path[len(prefix):]
        with self.server.lock:
            if delete:
                resource = self.server.resources.pop(response_id, None)
            else:
                resource = self.server.resources.get(response_id)
        if resource is None:
            self.send_error(404)
        else:
            self.send_json(200, {"id": response_id, "deleted": True} if delete else resource)

    def read_body(self):
        # Spring's streaming request factory can send JSON using HTTP/1.1 chunks.
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0:
                raise ValueError("Expected a JSON request body.")
            return self.rfile.read(length)
        chunks = bytearray()
        while True:
            size = int(self.rfile.readline().partition(b";")[0], 16)
            if size == 0:
                while self.rfile.readline() not in (b"\r\n", b""):
                    pass
                return chunks
            if size < 0:
                raise ValueError("Invalid chunk size.")
            chunks.extend(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError("Invalid chunk terminator.")

    def do_POST(self):
        if self.path == "/release" and self.server.gate is not None:
            self.server.gate.set()
            self.send_json(200, {"released": True})
            return
        if self.path != "/v1/responses":
            self.send_error(404)
            return
        room_id = None
        try:
            payload = json.loads(self.read_body())
            model_input = json.loads(payload["input"])
            room_id = int(model_input["roomId"])
            if bool(payload.get("background")) != self.server.background or bool(payload.get("store")) != self.server.background:
                raise ValueError("Expected report generation mode to match this fixture.")
            if self.server.background:
                attempt = str(uuid.UUID(payload["metadata"]["report_attempt"]))
                if self.server.backend_port is None:
                    raise ValueError("The local webhook backend is unavailable.")
            draft = make_draft(model_input)
        except (KeyError, TypeError, ValueError) as error:
            self.server.record_request(room_id)
            self.send_json(400, {"error": str(error)})
            return
        ordinal = self.server.record_request(room_id)
        output_text = {"type": "output_text", "text": json.dumps(draft, ensure_ascii=False)}
        response = {"id": f"resp_mock_{ordinal}", "object": "response"}
        result = {"status": "completed", "output": [{"type": "message", "role": "assistant", "content": [output_text]}]}
        if self.server.background:
            response.update({"status": "queued", "metadata": {"report_attempt": attempt}})
            self.server.admit(room_id, response, result)
            self.send_json(200, response)
            return
        sample = self.server.begin(room_id)
        ok = self.server.wait_for_result()
        with self.server.lock:
            sample["endMs"] = time.time_ns() // 1_000_000
        if ok:
            self.send_json(200, {**response, **result})
        else:
            self.send_json(503, {"error": "Mock gate was not released in time."})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18641)
    parser.add_argument("--delay-ms", type=int, default=1000)
    args = parser.parse_args()
    if args.delay_ms < 0:
        parser.error("--delay-ms must be non-negative")
    with ReportMock(args.port, args.delay_ms) as server:
        print(f"Report mock listening at http://127.0.0.1:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
