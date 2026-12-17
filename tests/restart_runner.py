"""Exercise two successive JVMs against the same disposable PostgreSQL and Redis services."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import socket
import subprocess
import threading
import time

import requests

from test_runner import Api, TARGET, check


JAR = TARGET / "workflow-engine-0.0.1-SNAPSHOT.jar"
OUTPUT = TARGET / "restart"
HOST = "127.0.0.1"


class Stub(BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        self.server.keys.append(self.headers.get("Idempotency-Key"))
        self.send_response(503 if len(self.server.keys) == 1 else 200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"userId":42}')


@contextmanager
def engine(api, port, destination, polling):
    log_path = OUTPUT / ("worker.log" if polling else "scheduler-disabled.log")
    command = ["java", "-jar", str(JAR), f"--server.address={HOST}", f"--server.port={port}",
               f"--workflow.polling.enabled={str(polling).lower()}",
               f"--workflow.http.allowed-urls={destination}"]
    with log_path.open("wb") as log:
        process = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 90
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"Engine exited during startup. See {log_path}")
                try:
                    response = requests.get(f"{api.url}/history", auth=api.auth, timeout=5,
                                            allow_redirects=False)
                    if response.status_code == 200:
                        break
                    response.raise_for_status()
                except (requests.ConnectionError, requests.Timeout):
                    pass
                time.sleep(0.25)
            else:
                raise TimeoutError(f"Engine startup timed out. See {log_path}")
            yield
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def scenario(api, port, stub):
    destination = f"http://{HOST}:{stub.server_port}/lookup"
    steps = [
        {"stepId": "lookup", "type": "INTERNAL", "activityType": "HTTP_CALL", "retryCount": 1,
         "defaultInput": {"url": destination, "method": "POST", "body": {"user": "test"}}},
        {"stepId": "approve", "type": "EXTERNAL", "activityType": "APPROVE", "retryCount": 0},
    ]
    scheduled = [("WORKFLOW_STARTED", None, None), ("ACTIVITY_SCHEDULED", "lookup", 1)]
    timer = Api(api.base_url, OUTPUT / "timer")
    timer_step = {"stepId": "delay", "type": "TIMER", "defaultInput": {"durationSeconds": 1}, "retryCount": 0}
    waiting = [("WORKFLOW_STARTED", None, None), ("TIMER_STARTED", "delay", None)]
    with engine(api, port, destination, polling=False):
        api.call("start", {"definition": {"steps": steps}})
        api.verify_history(scheduled)
        timer.call("start", {"definition": {"steps": [timer_step]}})
        original = timer.verify_history(waiting)
    check(stub.keys, [], "no dispatch before restart")

    with engine(api, port, destination, polling=True):
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            history = api.call("history")
            if len(history) >= 6 or history[-1]["eventType"] == "WORKFLOW_FAILED":
                break
            time.sleep(0.25)
        pending = scheduled + [
            ("ACTIVITY_FAILED", "lookup", 1),
            ("ACTIVITY_SCHEDULED", "lookup", 2),
            ("ACTIVITY_COMPLETED", "lookup", 2),
            ("ACTIVITY_SCHEDULED", "approve", 1),
        ]
        history = api.verify_history(pending)
        check(history[2]["retryable"], True, "503 classification")
        check(json.loads(history[4]["payload"]), {"userId": 42}, "worker result")
        callback = "activity/approve/complete?attempt=1"
        with ThreadPoolExecutor(max_workers=5) as pool:
            resumes = [pool.submit(api.call, "resume") for _ in range(4)]
            api.call(callback, {"approved": True})
            for resume in resumes:
                resume.result()
        api.call(callback, {"approved": True}, 409)
        api.call("resume")
        api.verify_completed(pending + [
            ("ACTIVITY_COMPLETED", "approve", 1),
            ("WORKFLOW_COMPLETED", None, None),
        ])
        deadline = time.monotonic() + 10
        while timer.call("state")["status"] == "RUNNING" and time.monotonic() < deadline:
            time.sleep(0.25)
        fired = timer.verify_completed(waiting + [
            ("TIMER_FIRED", "delay", None),
            ("WORKFLOW_COMPLETED", None, None),
        ])
        check(fired[:2], original, "timer start and original deadline survived restart")
        due = datetime.fromisoformat(original[1]["deadline"].replace("Z", "+00:00"))
        started_at = datetime.fromisoformat(original[1]["timestamp"].replace("Z", "+00:00"))
        fired_at = datetime.fromisoformat(fired[2]["timestamp"].replace("Z", "+00:00"))
        check(due - started_at, timedelta(seconds=1), "timer delay")
        check(fired_at >= due, True, "timer never fires early")
    check(len(stub.keys), 2, "worker request count")
    check(bool(stub.keys[0]), True, "idempotency key present")
    check(stub.keys[0], stub.keys[1], "stable idempotency key")


def main():
    if not JAR.is_file():
        raise FileNotFoundError(f"Build the executable jar first: {JAR}")
    with ThreadingHTTPServer((HOST, 0), Stub) as stub:
        stub.keys = []
        with socket.socket() as reservation:
            reservation.bind((HOST, 0))
            port = reservation.getsockname()[1]
        api = Api(f"http://{HOST}:{port}/api/v1/workflows", OUTPUT)
        thread = threading.Thread(target=stub.serve_forever)
        thread.start()
        try:
            api.run(lambda client: scenario(client, port, stub))
        finally:
            stub.shutdown()
            thread.join()


if __name__ == "__main__":
    main()
