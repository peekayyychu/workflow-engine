# Workflow API

Use HTTP Basic authentication with `WORKFLOW_API_USERNAME` (default `workflow`) and
`WORKFLOW_API_PASSWORD`. Send JSON bodies with `Content-Type: application/json`.
Instance paths below are relative to `http://localhost:8081/api/v1/workflows/{workflowId}`.
Choose a fresh, nonblank ID of at most 255 characters.

## Dashboard

The authenticated dashboard at `/` uses two additional GET routes.

- `GET /api/v1/workflows` returns up to 100 durable instances in descending start-event ID order. An empty database returns `[]`. The response excludes payloads and legacy histories without an instance. The active step type is null for terminal instances.
- `GET /api/v1/csrf` supplies the browser's CSRF token. Send the returned `token` in the header named by `headerName` on same-origin POSTs, with the same browser session and Basic credentials.

Example list response

```json
[{"workflowId":"ticket-42","status":"RUNNING","totalEvents":2,"startedAt":"2026-01-01T12:00:00Z","lastUpdated":"2026-01-01T12:00:00Z","stepType":"EXTERNAL"}]
```

## Start a workflow

`POST /start` validates the entire definition before writing events. This example
waits for approval, waits another 30 seconds, then sends an HTTP request. Configure
`workflow.http.allowed-urls` with the exact destination before starting the application.
Replace the example URL in both places with your endpoint.

```json
{
  "initialInput": {"ticket": 42},
  "definition": {
    "steps": [
      {"stepId": "approve", "type": "EXTERNAL", "retryCount": 1},
      {"stepId": "pause", "type": "TIMER", "retryCount": 0,
       "defaultInput": {"durationSeconds": 30}},
      {"stepId": "notify", "type": "INTERNAL", "activityType": "HTTP_CALL", "retryCount": 2,
       "defaultInput": {"url": "https://example.org/approved", "method": "POST",
                        "body": {"reviewerId": "${approve.userId}"}}}
    ]
  }
}
```

A successful start returns HTTP 200 with the start event. Example response fields include

```json
{"workflowId":"ticket-42","sequenceNumber":1,"eventType":"WORKFLOW_STARTED","payload":"{\"ticket\":42}"}
```

- A nonblank `payload` string takes precedence over `initialInput`. Otherwise the start event stores the serialized input object, defaulting to `{}`.
- Steps run in order. Each `stepId` must be unique and contain 1 to 255 ASCII letters, digits, underscores or hyphens. Multiple steps can share a handler type.
- An `EXTERNAL` step waits for a callback. An `INTERNAL` step requires a registered `activityType`. The built-in `HTTP_CALL` accepts only explicitly allowed URLs and expects an empty response or a JSON object.
- A `TIMER` requires an integer `durationSeconds` between 1 and 2147483647 and no `activityType`. The deadline persists across restarts.
- `defaultInput` defaults to `{}`. A complete expression such as `${approve.userId}` preserves the output value's type. Embedded expressions produce strings. A missing reference fails the workflow without retrying.

## Report external results

Read the pending `ACTIVITY_SCHEDULED` event to obtain its `stepId` and one-based `attempt`.
For the example above, send `POST /activity/approve/complete?attempt=1` with
`{"userId":7}`. A missing or JSON null body produces `{}`. Include `userId` here
because the later HTTP step references it. The HTTP 200 response includes

```json
{"workflowId":"ticket-42","sequenceNumber":3,"eventType":"ACTIVITY_COMPLETED","stepId":"approve","attempt":1,"payload":"{\"userId\":7}"}
```

To report failure instead, send `POST /activity/approve/fail?attempt=1` with a
failure description such as `{"error":"review timed out"}`. HTTP 200 returns the
`ACTIVITY_FAILED` event. External failures are retryable. With one retry available,
the next pending callback requires `attempt=2`.

`retryCount` allows 0 to 100 additional attempts and defaults to 0. Internal transient failures use
exponential backoff starting at one second and capped at 32 seconds. Permanent
failures and exhausted retries produce a single `WORKFLOW_FAILED` event. Workers
can redeliver work after a lease expires. HTTP receivers should deduplicate effects
using the stable per-step `Idempotency-Key` header.

## Inspect or resume an instance

| Request | HTTP 200 response |
| --- | --- |
| `GET /history` | Events in sequence order, or `[]` for an unknown ID. Event payloads are strings. |
| `GET /state` | Replayed events, `status` (`RUNNING`, `COMPLETED` or `FAILED`), sequence, completed steps and pending timers. |
| `POST /resume` | Empty body. Rechecks the existing deadline, advances due work and leaves terminal histories unchanged. |

| HTTP status | Meaning |
| --- | --- |
| 400 | Invalid start, missing or malformed attempt, or unreadable JSON. |
| 401 | Missing or invalid credentials. |
| 403 | Browser POST without a valid CSRF token. |
| 404 | Unknown state or no runnable instance for a command. |
| 409 | Reused workflow ID, stale or duplicate callback, incorrect step or attempt, callback for an internal step or timer, or unresolved concurrency conflict. |

## Persistence and upgrades

Each command locks the instance and checks its version. PostgreSQL commits events,
instance changes, tasks and timer changes together. A conflict retries the entire
command in a fresh transaction, up to three attempts. The original definition is a
versioned PostgreSQL snapshot. Redis caches it after commit for one hour. Missing
or mismatched cache entries fall back to the snapshot. Template edits have no
effect on existing instances.

Existing histories without a durable definition remain read-only. Their IDs stay
reserved. Start new instances with explicit step IDs and types. The old
`activityName` request field and manual workflow-level `/complete` and `/fail`
commands are no longer supported.
