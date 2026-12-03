"""Keep one dedicated k6 browser signed in while an operator schedules polls in existing QA rooms."""
import argparse
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import secrets
import shutil
import subprocess
import threading
import time


def read_schedule(path):
    if not path.exists():
        return {"state": "wait"}
    try:
        state = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return {"state": "stop"}
    if state.get("state") == "run" and type(state.get("startAtMs")) is int:
        return {"state": "run", "startAtMs": state["startAtMs"]}
    return {"state": "stop"}


def serve_schedule(directory):
    route = "/" + secrets.token_urlsafe(24)
    class ScheduleHandler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != route:
                self.send_error(404)
                return
            payload = json.dumps(read_schedule(directory / "schedule.json")).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), ScheduleHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, "http://127.0.0.1:" + str(server.server_port) + route


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plan", type=Path, help="Host plan containing six room IDs, exact titles, run IDs and poll types")
    plan = parser.parse_args().plan.resolve(strict=True)
    if (plan.parent / "schedule.json").exists():
        parser.error("This plan already has a schedule. Use a fresh campaign directory.")
    script = Path(__file__).with_name("production-polls-naver.js")
    k6 = shutil.which("k6")
    if not k6:
        parser.error("k6 is unavailable")
    keys = {"PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "COMSPEC", "LOCALAPPDATA", "APPDATA", "USERPROFILE", "HOME"}
    env = {key: value for key, value in os.environ.items() if key.upper() in keys}
    server, control = serve_schedule(plan.parent)
    env.update(K6_NO_USAGE_REPORT="true", K6_BROWSER_HEADLESS="false", HOST_MODE="run",
               HOST_PLAN_FILE=plan.as_posix(), QA_CONTROL_URL=control)
    logfile = plan.parent / ("browser-host-" + str(time.time_ns()) + ".jsonl")
    try:
        with logfile.open("x", encoding="utf-8") as log, subprocess.Popen(
            [k6, "run", "--address", "127.0.0.1:0", "--log-format", "raw", "--quiet", "--no-color",
             "--summary-mode", "disabled", str(script)], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            encoding="utf-8", errors="replace", stdin=subprocess.DEVNULL
        ) as proc:
            for line in proc.stdout:
                marker, _, raw = line.strip().partition(" ")
                if marker not in {"MAIN300_BROWSER_LOGIN", "MAIN300_BROWSER_OWNER", "MAIN300_HOST_READY",
                                  "MAIN300_HOST_POLL", "MAIN300_HOST_RESULT"}:
                    continue
                item = json.loads(raw)
                item.update(event=marker, observedAtMs=time.time_ns() // 1_000_000)
                print(json.dumps(item, ensure_ascii=False), file=log, flush=True)
                print(marker, flush=True)
            return proc.wait()
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
