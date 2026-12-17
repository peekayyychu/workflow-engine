# Cadence improvement plan

This review covers commit `0f1e76f` of the Java 21 and Spring Boot workflow engine. The findings describe that revision. The design and acceptance criteria below are proposed changes.

**First milestone** — Run a two-step workflow through a JVM restart, a worker failure, duplicate callbacks, and concurrent resume requests. Each step should produce one accepted result, and the workflow should end with exactly one terminal event.

## Architecture assessment

Keep the [decision interface](../src/main/java/com/engine/service/WorkFlowDecision.java), the separation between decisions and orchestration, the activity handler abstraction, and the ordered PostgreSQL event history. These make individual decisions testable and provide a basis for replay.

The [current architecture](../README.md#current-architecture) splits execution across PostgreSQL, Redis, and in-process work. PostgreSQL can record that work was scheduled even when no worker received it. Redis holds the definition needed to resume an instance. Timers depend on sleeping virtual threads. Recovery needs a durable record of the definition, outstanding work, and deadlines.

## P0 — Execution blockers

### P0-01 — Register and validate activity handlers

**Reproduced.** Spring discovered no `ActivityHandler` beans. [HttpActivityHandler](../src/main/java/com/engine/activity/HttpActivityHandler.java#L9) has no bean registration. The [worker](../src/main/java/com/engine/activity/ActivityWorkerListener.java#L40) silently keeps the first handler for a duplicate name and fails scheduled activities with no handler. The [recorded run](../tests/api_responses.log#L115) shows this failure for `fetchUserData`.

Register supported handlers, reject duplicate registrations, and distinguish worker-executed steps from steps awaiting external callbacks. Validate handler types before starting a workflow. Restrict allowed HTTP destinations before enabling `HTTP_CALL`.

**Verify** that a known handler executes, an unknown internal type fails validation before any events are written, and an external step waits for its callback.

### P0-02 — Repair timer replay and firing

**Reproduced.** [State reconstruction](../src/main/java/com/engine/service/WorkFlowEventService.java#L83) throws on the first timer because [both sets](../src/main/java/com/engine/model/WorkFlowState.java#L21) are uninitialized. In isolated decision checks, both started and fired timers returned `ScheduleTimer`.

- Initialize the collections and [map timer events](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L123) so `TIMER_STARTED` means scheduled and `TIMER_FIRED` means completed.
- Handle `FireTimer` explicitly in the [orchestrator](../src/main/java/com/engine/service/WorkFlowOrchestrator.java#L67). Initial and resumed timers should use the same scheduling path.
- Persist deadlines and claim due timers atomically. Pass evaluation time into the decision engine so replay tests can control the clock.

**Verify** that resume before the deadline preserves the original deadline, resume after it fires once, and replay after firing advances to the next step.

### P0-03 — Inject the JSON mapper

**Reproduced.** [VariableResolver](../src/main/java/com/engine/resolver/VariableResolver.java#L35) declares a non-final `ObjectMapper` field that Lombok omits from the required-arguments constructor. Reading valid JSON throws a null-pointer exception that the resolver reports as a parsing failure.

Declare the mapper `final` and inject the configured Spring bean. Treat permanently invalid references as non-retryable.

**Verify** that `${fetchUserData.userId}` preserves the original value type, embedded expressions interpolate correctly, and missing paths produce useful errors.

### P0-04 — Enforce terminal workflow states

**Reproduced.** The [decision engine](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L34) returns another failure for an already failed workflow and can complete a finished workflow again. The [controller](../src/main/java/com/engine/controller/WorkFlowController.java#L75) accepts late callbacks. The [recorded history](../tests/api_responses.log#L225) contains these transitions.

| Sequence | Event |
| --- | --- |
| 6 | `WORKFLOW_FAILED` |
| 7 | `ACTIVITY_COMPLETED` |
| 8–9 | `WORKFLOW_FAILED` twice |

Validate transitions in the same transaction that writes events. Make resume harmless for terminal instances. Accept callbacks only for the current pending attempt. Keep retryable activity failures separate from terminal workflow failures.

**Verify** that late callbacks, retries, and repeated resume requests leave completed and failed histories unchanged.

### P0-05 — Make activity delivery durable

**Identified by inspection.** The [orchestrator](../src/main/java/com/engine/service/WorkFlowOrchestrator.java#L47) records `ACTIVITY_SCHEDULED` and then publishes an in-process Spring event. A crash between those operations leaves no worker task. On resume, the [scheduled branch](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L65) returns `Wait` for an ordinary activity.

Write a durable activity task alongside the scheduling event in one PostgreSQL transaction. Workers should claim tasks with expiring leases and use stable idempotency keys for external effects.

**Verify** by stopping the process after commit and before dispatch. Restart it and confirm that a worker picks up the task without manual intervention.

## P1 — Consistency and API contracts

### P1-01 — Serialize competing decisions

The [orchestrator](../src/main/java/com/engine/service/WorkFlowOrchestrator.java#L33) reads history, decides, and writes separately. Two callers can act on the same history. The [sequence constraint](../src/main/java/com/engine/model/WorkFlowEvent.java#L22) allows the same logical decision at different sequence numbers. Internal calls to [appendEvent](../src/main/java/com/engine/service/WorkFlowEventService.java#L48) also bypass Spring's retry and transaction proxies.

Move the transactional write into a separate bean. Check the expected workflow version when committing a decision. On conflict, reload history and reevaluate. Test two simultaneous resumes and assert one new activity task.

### P1-02 — Separate step IDs from activity types

**Reproduced.** The [status map](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L111) uses activity names as keys. Two steps with the same name completed after a single result.

Give each [workflow step](../src/main/java/com/engine/model/WorkflowStep.java#L5) a unique `stepId` and a separate `activityType`. Record the step ID and attempt number with each activity event. Test that `fetchCustomer` and `fetchOrders` can both use `HTTP_CALL` and retain independent results and retry counts.

### P1-03 — Preserve the definition used at start

The [start endpoint](../src/main/java/com/engine/controller/WorkFlowController.java#L41) persists the start event before saving the definition in [Redis](../src/main/java/com/engine/registry/RedisWorkflowDefinitionRegistry.java#L32). A failed write or later cache loss can prevent resume.

Persist an immutable, versioned definition snapshot with the workflow instance in PostgreSQL. Use Redis as a cache. Verify that clearing the cache or updating a template leaves existing instances resumable with their original definitions.

### P1-04 — Validate requests and define payload semantics

| Observed behavior | Required regression check |
| --- | --- |
| [Start](../src/main/java/com/engine/controller/WorkFlowController.java#L38) dereferences an optional body and accepts repeated starts | Invalid requests return a client error without writing events. Reusing an ID cannot replace an active definition. |
| [Initial input](../src/main/java/com/engine/model/request/WorkFlowStartRequest.java#L17) is ignored | A request containing only `initialInput` preserves it. Define precedence when both payload forms are supplied. |
| [Output collection](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L104) throws for an omitted completion payload, reproduced in isolation | Either support empty output throughout or reject it before recording completion. |
| [Timer detection](../src/main/java/com/engine/service/WorkFlowDecisionEngine.java#L132) infers type from names or input keys and assumes non-null input | Explicit step types and validated inputs prevent accidental timers and null dereferences. |

### P1-05 — Classify failures before retrying

The [worker](../src/main/java/com/engine/activity/ActivityWorkerListener.java#L59) catches handler errors and failures to persist successful results together. Repeating an external action after a persistence failure can duplicate its effects.

Retry transient failures with bounded backoff. Reject configuration errors early. Reconcile successful work whose result could not be saved. Test a worker interruption and a database failure immediately after a successful handler call.

## Proposed architecture

Keep a modular monolith. Use PostgreSQL to commit workflow transitions and pending work together. The task table can serve as a transactional outbox for local workers.

```mermaid
flowchart TD
    API[Workflow API] --> Commands[Workflow command service]
    Commands --> Projection[State reconstruction]
    Commands --> Decisions[Deterministic decision engine]
    subgraph DB[PostgreSQL]
        Instances[Workflow instances and versions]
        Definitions[Definition snapshots]
        Events[Event history]
        Tasks[Activity tasks]
        Timers[Timer deadlines]
    end
    Projection --> Events
    Projection --> Definitions
    Commands --> Instances
    Commands --> Definitions
    Commands --> Events
    Commands --> Tasks
    Commands --> Timers
    Workers[Activity workers] --> Tasks
    Workers --> Handlers[Activity handlers]
    Workers --> Commands
    Scheduler[Timer scheduler] --> Timers
    Scheduler --> Commands
    Definitions -.-> Cache[(Redis cache)]
```

| Proposed table | Responsibility |
| --- | --- |
| `workflow_instance` | Lifecycle, expected version, definition reference |
| `workflow_definition` | Immutable definition snapshots |
| `workflow_event` | Existing ordered, append-only history |
| `activity_task` | Step identity, attempts, leases, results and idempotency keys |
| `workflow_timer` | Deadlines and firing status |

## Verification baseline

The review used CodeGraph to trace callers and verified all 27 indexed Java files against the working tree. Maven 3.9.16 ran the [single Spring context test](../src/test/java/com/engine/workflow_engine/WorkflowEngineApplicationTests.java) against disposable PostgreSQL 16 and Redis 7 containers. It passed. A local PowerShell wrapper error required using the cached Maven distribution directly.

Temporary Java checks reproduced the failures marked above. Those checks are not committed. Concurrency, crash recovery, and cache loss still need integration tests. The [Python runner](../tests/test_runner.py#L80) logs HTTP errors without reliably failing the process. Make it assert expected response codes, final state, and event order.

For local verification, run `docker compose up -d postgres redis` followed by `./mvnw test` or `.\mvnw.cmd test` on Windows. Add JUnit Jupiter tests for decision replay and variable resolution. Use disposable services for integration tests that interrupt workers, restart the application, or clear Redis.

## Implementation order

Include regression tests with each change. P0 items block basic execution. Some P1 changes are prerequisites for durable recovery.

1. **Correctness** — Fix handler registration, timer replay, mapper injection, terminal states, and missing payloads.
2. **Domain model** — Introduce step and attempt IDs, explicit step types, lifecycle rules, and validated requests.
3. **Consistency** — Commit versioned transitions atomically and deduplicate commands and callbacks.
4. **Recovery** — Persist definition snapshots, activity tasks, leases, and timer deadlines. Exercise the two-step milestone under failures.
5. **Operations** — Add access controls, externalize credentials, adopt database migrations, and instrument task latency, retries, and overdue timers.
6. **Maintenance and performance** — Register or remove the [unused executor factory](../src/main/java/com/engine/configuration/TaskExecutorConfiguration.java#L16), remove the [duplicate Redis dependency](../pom.xml#L80), and scope the test starter to tests. Standardize `Workflow` naming gradually, separate generated logs from fixtures, and measure replay cost before adding state snapshots.
