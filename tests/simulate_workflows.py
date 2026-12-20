"""Create and verify dashboard traffic against a running Cadence instance."""

import argparse
import os
import time
import uuid

import requests

from test_runner import BASE_URL, check


# Run in order so the last workflow is ready for manual interaction.
SCENARIOS = [
    ("inventory-sync", "reserve", "success"),
    ("invoice-export", "publish", "retry"),
    ("customer-onboarding", "verify", "pending"),
    ("refund-request", "authorize", "failed"),
    ("email-digest", "deliver", "timer"),
    ("order-fulfillment", "dispatch", "success"),
    ("data-import", "validate", "retry"),
    ("report-generation", "publish", "success"),
    ("subscription-renewal", "charge", "failed"),
    ("account-setup", "verify", "pending"),
    ("payment-processing", "capture", "success"),
    ("expense-approval", "review", "pending"),
]


def call(session, path="", body=None):
    url = BASE_URL.rstrip("/") + path
    response = session.request("POST" if body is not None else "GET", url,
                               json=body, timeout=15, allow_redirects=False)
    check(response.status_code, 200, url)
    return response.json() if response.content else None


def simulate(session, batch, name, step, scenario, delay):
    workflow_id = f"{name}-{batch}"
    root = "/" + workflow_id
    steps = [{"stepId": "prepare", "type": "EXTERNAL"},
             {"stepId": step, "type": "EXTERNAL", "retryCount": 1}]
    if scenario == "timer":
        steps.append({"stepId": "cooldown", "type": "TIMER", "defaultInput": {"durationSeconds": 2}})
    call(session, root + "/start", {"initialInput": {"simulation": batch}, "definition": {"steps": steps}})
    time.sleep(delay)
    call(session, root + "/activity/prepare/complete?attempt=1", {"ready": True})
    callback = f"{root}/activity/{step}"
    expected = "COMPLETED"
    if scenario == "pending":
        expected = "RUNNING"
    elif scenario in ("failed", "retry"):
        call(session, callback + "/fail?attempt=1", {"error": "Simulated timeout"})
        time.sleep(delay)
        if scenario == "failed":
            call(session, callback + "/fail?attempt=2", {"error": "Retry timed out"})
            expected = "FAILED"
        else:
            call(session, callback + "/complete?attempt=2", {"recovered": True})
    else:
        call(session, callback + "/complete?attempt=1", {"success": True})

    state = call(session, root + "/state")
    if scenario == "timer":
        deadline = time.monotonic() + 15
        while state["status"] == "RUNNING" and time.monotonic() < deadline:
            time.sleep(0.5)
            state = call(session, root + "/state")
        check(state["events"][-2]["eventType"], "TIMER_FIRED", workflow_id)
    check(state["status"], expected, workflow_id)
    if scenario == "pending":
        last = state["events"][-1]
        check((last["eventType"], last["stepId"]), ("ACTIVITY_SCHEDULED", step), workflow_id)
    if scenario in ("retry", "failed"):
        check(state["events"][-2]["attempt"], 2, workflow_id)
    print(f"{expected:10} {workflow_id} ({scenario})", flush=True)
    return workflow_id, (expected, state["totalEvents"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--delay", type=float, default=0.5, help="seconds between simulated steps")
    args = parser.parse_args()
    if args.delay < 0:
        parser.error("--delay must be nonnegative")
    if not os.getenv("WORKFLOW_API_PASSWORD"):
        parser.error("set WORKFLOW_API_PASSWORD to the running engine's password")

    batch = uuid.uuid4().hex[:8]
    print(f"Creating {len(SCENARIOS)} persistent test runs at {BASE_URL}. Search for {batch}.", flush=True)
    with requests.Session() as session:
        session.auth = (os.getenv("WORKFLOW_API_USERNAME", "workflow"), os.environ["WORKFLOW_API_PASSWORD"])
        call(session)  # Verify the dashboard endpoint before creating any runs.
        expected = dict(simulate(session, batch, *case, args.delay) for case in SCENARIOS)
        actual = {run["workflowId"]: (run["status"], run["totalEvents"]) for run in call(session)}
        for workflow_id, result in expected.items():
            check(actual.get(workflow_id), result, f"dashboard summary for {workflow_id}")
    print("Verified 7 completed, 2 failed and 3 running. Open a running workflow to submit a result.")


if __name__ == "__main__":
    main()
