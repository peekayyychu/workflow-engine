# Cadence implementation handoffs

Each row is a small assignment from the [review](improvements.md). The section identifies the assigned agent. Start with the named files under `src/main/java/com/engine`, the matching tests under `src/test/java/com/engine`, and the indicated review item. The contracts below are the only dependencies across assignments.

## Domain agent

Use `springboot-tdd` for request and replay regressions. Keep the decision engine independent of the database, scheduler and wall clock.

| ID | Review | Problem and files | Acceptance check |
| --- | --- | --- | --- |
| D1 | P1-02 | Separate identity from execution in `model/WorkflowStep`, `StepType`, `WorkFlowEvent` | Two steps sharing a handler keep separate attempts and outputs |
| D2 | P1-04 | Validate definitions in `service/WorkflowValidator` | Reject empty steps, duplicate IDs, missing types, invalid retries and bad timer durations before starting |
| D3 | P1-04 | Normalize `model/request/WorkFlowStartRequest` and missing input | Nonblank payload wins, otherwise preserve initial input or use an empty object |
| D4 | P0-03 | Inject the mapper in `resolver/VariableResolver` | Whole expressions preserve types, embedded expressions interpolate, missing paths identify the step |
| D5 | P0-02 | Initialize timer sets in `model/WorkFlowState` and project history in `service/WorkFlowEventService` | Replay adds pending timers and removes fired ones |
| D6 | P0-02 | Pass the evaluation time to `service/WorkFlowDecisionEngine` | Wait before the original deadline and fire once when due |
| D7 | P0-04 | Distinguish activity and workflow failure in the projection and decision engine | Stop at the first terminal event, retry only eligible attempts |
| D8 | P1-04 | Collect completion output in `WorkFlowDecisionEngine` | Empty output cannot break completion |
| D9 | Maintenance | Simplify `pom.xml`, `WorkflowEngineApplication` and `configuration/` | One Redis starter, test scope for tests, no unused executor, scheduled polling and injectable clock |
| D10 | Operations | Configure authentication in `configuration/WorkflowSecurityConfiguration` | Anonymous requests fail, authenticated clients can access the API and metrics |
| D11 | Operations | Externalize credentials in `compose.yaml` and `application.properties` | Database and API passwords come from the environment, Flyway owns schema changes |
| D12 | Maintenance | Measure replay in the service tests | Compare event counts before considering state snapshots |

## Commands agent

Use `event-store-design` for the append and replay boundary. Exercise this batch in `WorkflowCommandTests` with isolated workflow IDs, PostgreSQL and Redis.

| ID | Review | Problem and files | Acceptance check |
| --- | --- | --- | --- |
| C1 | P1-01 | Add instance versions and event metadata in `db/migration/V1__workflow.sql` | New databases migrate and historical IDs cannot be reused |
| C2 | P1-03 | Snapshot definitions in `registry/PostgresWorkflowDefinitionRegistry` | Instance, versioned snapshot and first event commit together |
| C3 | P1-03 | Verify cached definitions against the instance hash | Missing or replaced cache entries fall back to the original snapshot |
| C4 | P1-01 | Move writes to `service/WorkflowCommands` | Lock the instance, check the expected version and roll back partial transitions |
| C5 | P1-01 | Retry conflicts in `service/WorkFlowOrchestrator` | Reevaluate committed history in a fresh transaction |
| C6 | P0-04 | Guard callbacks in `controller/WorkFlowController` and `WorkflowCommands` | Only the pending external step and attempt can accept a callback |
| C7 | P0-04 | Restrict terminal transitions in the command loop | Repeated resume and late callbacks cannot append events |
| C8 | P0-02 | Schedule and fire timers through one command path | Concurrent resumes after expiry create exactly one next task |
| C9 | P0-05 | Couple step scheduling and work insertion in `WorkflowCommands` | Internal tasks commit with their events, external steps await callbacks |
| C10 | P0-03 | Classify unresolved inputs at scheduling | Permanent errors fail once without dispatch |
| C11 | P1-04 | Document changed endpoints in [the API guide](workflow-api.md) | Examples include payloads, attempts, status codes and upgrade behavior |

## Workers agent

Use `springboot-tdd` for isolated handler and store tests. Keep external calls outside workflow transactions.

| ID | Review | Problem and files | Acceptance check |
| --- | --- | --- | --- |
| W1 | P0-01 | Build `activity/ActivityHandlerRegistry` from Spring beans | Duplicate names fail registration and unknown handlers fail validation |
| W2 | P0-01 | Restrict `activity/HttpActivityHandler` | Exact destinations only, default deny, no redirects, bounded timeouts |
| W3 | P0-05 | Add tasks and deadlines in `db/migration/V2__work.sql` | Unique task per attempt and timer per step |
| W4 | P0-05 | Lease tasks in `activity/WorkStore` | Expired work can be reclaimed and stale leases cannot finish |
| W5 | P0-05 | Propagate the effect key via `ActivityHandler` | Reclaims and retries send the same idempotency key |
| W6 | P1-05 | Persist outcomes separately in `activity/ActivityWorker` | Retry failed writes without repeating a successful handler while the lease holds |
| W7 | P1-05 | Classify failures and bound backoff | Interruptions preserve the lease for recovery, transient failures retry, permanent errors stop |
| W8 | P0-02 | Poll deadlines in `activity/WorkPoller` and claim in `WorkStore` | Exactly one conditional update can mark a timer fired |
| W9 | Operations | Instrument worker and timer paths | Measure task latency, retries and overdue time |
| W10 | Verification | Strengthen `tests/test_runner.py` | Exit nonzero on unexpected HTTP status, final state or order, separate generated logs from fixtures |
| W11 | Milestone | Restart the packaged JVM in `tests/restart_runner.py` | Recover unclaimed work, retry a failed worker call, race resumes and reject duplicate callbacks |

## Integration order

1. Agree on D1 and the handler contract W1. D2 validates internal handlers before C2 can create an instance.
2. Apply C1 before W3. C4 owns the transaction for C2, C8 and C9. W4 claims committed work independently.
3. Run replay, resolver, validation and worker unit tests. Then run command, lease, authentication and migration checks against disposable services.
4. Package the application, run W10 and W11, and inspect the histories. Each step in W11 must have exactly one accepted result and the workflow must have one terminal event.
