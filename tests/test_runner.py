"""Run against a live API with WORKFLOW_API_PASSWORD and optional WORKFLOW_BASE_URL."""

import html
import json
import os
from pathlib import Path
from threading import Lock
import uuid

import requests


TARGET = Path(__file__).resolve().parents[1] / "target"
BASE_URL = os.getenv("WORKFLOW_BASE_URL", "http://localhost:8081/api/v1/workflows")


def check(actual, expected, description):
    if actual != expected:
        raise AssertionError(f"{description}: expected {expected!r}, got {actual!r}")


class Api:
    def __init__(self, base_url, output):
        self.workflow_id = "wf-e2e-" + uuid.uuid4().hex
        self.base_url = base_url.rstrip("/")
        self.url = f"{self.base_url}/{self.workflow_id}"
        self.auth = (os.getenv("WORKFLOW_API_USERNAME", "workflow"), os.environ["WORKFLOW_API_PASSWORD"])
        self.output = output
        self.output.mkdir(parents=True, exist_ok=True)
        self.lock = Lock()
        self.calls = []
        for name in ("api_responses.log", "errors.log"):
            (output / name).write_text("", encoding="utf-8")

    def call(self, path, body=None, expected=200):
        method = "GET" if path in ("history", "state") else "POST"
        response = requests.request(method, f"{self.url}/{path}", auth=self.auth, json=body,
                                    timeout=15, allow_redirects=False)
        with self.lock:
            self.calls.append((method, path, response.status_code, expected))
            record = {"method": method, "path": path, "request": body, "status": response.status_code,
                      "expected": expected, "response": response.text}
            with (self.output / "api_responses.log").open("a", encoding="utf-8") as log:
                print(json.dumps(record), file=log)
        check(response.status_code, expected, f"{method} {path} ({response.text[:300]})")
        if response.content and expected == 200:
            return response.json()

    def verify_history(self, expected):
        history = self.call("history")
        actual = [(event["eventType"], event.get("stepId"), event.get("attempt")) for event in history]
        check(actual, expected, "event order, step identity and attempts")
        check([e["sequenceNumber"] for e in history], list(range(1, len(expected) + 1)), "sequence")
        for event in history:
            check(event["workflowId"], self.workflow_id, "event workflow")
        return history

    def verify_completed(self, expected):
        history = self.verify_history(expected)
        state = self.call("state")
        check(state["status"], "COMPLETED", "terminal status")
        check(state["currentSequenceNumber"], len(expected), "state sequence")
        check(state["totalEvents"], len(expected), "total events")
        check(state["events"], history, "state and history")
        check(set(state["completedList"]), {s for t, s, _ in expected if t in ("ACTIVITY_COMPLETED", "TIMER_FIRED")},
              "completed steps")
        return history

    def run(self, scenario):
        try:
            scenario(self)
        except Exception as error:
            (self.output / "errors.log").write_text(str(error) + "\n", encoding="utf-8")
            raise
        finally:
            rows = "".join(
                f'<tr><td>{i}</td><td>{method} {html.escape(path)}</td>'
                f'<td class="{"ok" if status == expected else "error"}">{status}</td><td>{expected}</td></tr>'
                for i, (method, path, status, expected) in enumerate(self.calls, 1)
            )
            report = f"""<!doctype html><meta charset="utf-8"><title>Workflow trace</title>
<style>body{{font:16px sans-serif;margin:3em}}td,th{{padding:.5em;text-align:left}}
tr:nth-child(even){{background:#f0f5fa}}.ok{{color:green}}.error{{color:red}}</style>
<h1>{self.workflow_id}</h1><table>
<tr><th>Step</th><th>Request</th><th>Actual</th><th>Expected</th></tr>{rows}</table>"""
            (self.output / "workflow_diagram.html").write_text(report, encoding="utf-8")
        print(f"Passed {self.workflow_id}. Reports in {self.output}")


def run_e2e_test(api):
    steps = [
        {"stepId": "fetch", "type": "EXTERNAL", "activityType": "FETCH", "retryCount": 0},
        {"stepId": "notify", "type": "EXTERNAL", "activityType": "EMAIL", "retryCount": 1},
    ]
    request = {"definition": {"steps": steps}, "initialInput": {"env": "test"}}
    unknown = {"stepId": "missing", "type": "INTERNAL", "activityType": "MISSING", "retryCount": 0}
    api.call("start", {"definition": {"steps": [unknown]}}, 400)
    api.verify_history([])
    api.call("start", request)
    api.call("start", request, 409)
    fetch = "activity/fetch/complete?attempt=1"
    api.call(fetch, {"userId": 123})
    api.call(fetch, {"userId": 123}, 409)
    api.call("activity/notify/fail?attempt=1", {"error": "temporary"})
    check(api.call("state")["status"], "RUNNING", "retryable failure")
    api.call("activity/notify/complete?attempt=1", {}, 409)
    api.call("activity/notify/complete?attempt=2")
    api.call("activity/notify/complete?attempt=2", {}, 409)
    api.call("resume")
    history = api.verify_completed([
        ("WORKFLOW_STARTED", None, None),
        ("ACTIVITY_SCHEDULED", "fetch", 1),
        ("ACTIVITY_COMPLETED", "fetch", 1),
        ("ACTIVITY_SCHEDULED", "notify", 1),
        ("ACTIVITY_FAILED", "notify", 1),
        ("ACTIVITY_SCHEDULED", "notify", 2),
        ("ACTIVITY_COMPLETED", "notify", 2),
        ("WORKFLOW_COMPLETED", None, None),
    ])
    check(json.loads(history[0]["payload"]), request["initialInput"], "initial input")
    check(history[4]["retryable"], True, "failure classification")
    check(json.loads(history[6]["payload"]), {}, "empty completion")


if __name__ == "__main__":
    Api(BASE_URL, TARGET / "e2e").run(run_e2e_test)
