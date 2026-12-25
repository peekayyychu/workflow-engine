# Worflow Engine

## Documentation

- [Cadence improvement plan](docs/improvements.md) covers the code and architecture review, proposed fixes, and verification steps.
- [Implementation handoffs](docs/work-breakdown.md) maps each change to its owner, files and acceptance check.
- [Workflow API](docs/workflow-api.md) describes step types, payloads, callbacks and upgrade behavior.

## Run locally

Use JDK 21 and Docker Compose. Set `SPRING_DATASOURCE_PASSWORD` and `WORKFLOW_API_PASSWORD` in the shell running the following commands. For a new disposable database you can generate both values in PowerShell.

```powershell
$env:SPRING_DATASOURCE_PASSWORD = [guid]::NewGuid().ToString("N")
$env:WORKFLOW_API_PASSWORD = [guid]::NewGuid().ToString("N")
docker compose up -d postgres redis
.\mvnw.cmd clean package
java -jar target/workflow-engine-0.0.1-SNAPSHOT.jar
```

Wait for both services to accept connections before building. For an existing volume use its current database password. The API and Actuator use HTTP Basic with username `workflow` by default. Use TLS outside local development. HTTP activities require an explicit comma-separated list of exact destinations, for example `--workflow.http.allowed-urls=https://example.org/approved`.

## Workflow dashboard

Open [Cadence](http://localhost:8081/) and enter `WORKFLOW_API_USERNAME` (default `workflow`) and the value of `WORKFLOW_API_PASSWORD` in the browser prompt. Spring Boot serves the dashboard from `src/main/resources/static/` as part of the JAR.

Select **Start workflow** to edit the sample request. Select a run to expand events, inspect JSON, or submit a result for the current external activity. **Resume** rechecks pending work. The dashboard polls every five seconds while visible. Counts, charts, search and status filters cover the latest 100 workflow instances.

### Simulate traffic

With the engine running, open a second PowerShell window in the repository root. Set the same API credentials there. For example, with the default username and Python's `requests` installed, enter the engine password when prompted.

```powershell
$env:WORKFLOW_API_PASSWORD = (Get-Credential -UserName workflow -Message "Cadence API password").GetNetworkCredential().Password
python tests/simulate_workflows.py
```

The simulator creates **12 persistent runs** per invocation. It checks both individual states and the dashboard summaries. Expect seven completions (including retries and a timer), two failures, and three pending external activities. Search for the printed batch ID. After verification, try **Fail** on a pending review, then **Complete** on attempt 2.

Use `--delay 0` to skip simulated pauses or `--delay 2` to watch the steps unfold. Leave timer polling enabled. Set `WORKFLOW_BASE_URL` to override `http://localhost:8081/api/v1/workflows`. Use a development database.

## Verify recovery

Use disposable PostgreSQL and Redis services. Both Python scripts need `requests` and the same environment as the application.

- Run `python tests/test_runner.py` against the running application. Inspect the trace in `target/e2e/`.
- Stop the application before running `python tests/restart_runner.py`. The script starts two successive JVMs with the packaged JAR and a local HTTP stub. It checks recovery, retries, concurrency and duplicate callbacks. Inspect `target/restart/`.
- Include `"-DmeasureReplay=true"` in the Maven test command to measure in-memory replay cost. The measurement excludes database access.

The checked-in files under `tests/` with `.log` and `.html` extensions are historical examples from the original review.

## Current architecture

```mermaid
flowchart LR
    Client --> API[Authenticated workflow API]
    API --> Commands[Workflow commands]
    Commands --> Replay[Projection and decisions]
    Commands --> DB[(PostgreSQL)]
    Commands --> Cache[(Redis definition cache)]
    DB -->|leased tasks| Worker[Activity worker]
    DB -->|due deadlines| Poller[Timer poller]
    Worker -->|result| Commands
    Worker --> Handler[Activity handler]
    Poller -->|resume| Commands
```

The command transaction updates the instance version, appends events and records pending work. Workers run external calls outside that transaction. A worker can retry a saved outcome without repeating the external call. An interruption before the outcome is saved can still repeat a call, so receivers must honor the idempotency key.

Authenticated metrics are available at `/actuator/metrics`. The runtime records `workflow.task.latency`, `workflow.task.retries` and `workflow.timer.overdue`.

<details>
<summary>Architecture at the time of the original review (0f1e76f)</summary>

```mermaid
flowchart TD

subgraph group_api["Workflow API"]
  node_controller["Workflow controller"]
end

subgraph group_runtime["Workflow runtime"]
  node_orchestrator["Workflow orchestrator"]
  node_decision_engine["Decision engine"]
  node_decision["Workflow decision"]
  node_resolver["Variable resolver"]
  node_timer_registry["Activity timer registry"]
  node_event_service["Event service"]
end

subgraph group_activities["Activity execution"]
  node_scheduled_event["Scheduled activity event"]
  node_worker["Activity worker"]
  node_handler["Activity handlers"]
  node_http_handler["HTTP activity"]
end

subgraph group_domain["Workflow domain"]
  node_configuration["Workflow configuration"]
  node_definition["Workflow definition"]
  node_step["Workflow step<br/>[WorkflowStep.java]"]
  node_event["Workflow event<br/>[WorkFlowEvent.java]"]
  node_state["Workflow state<br/>[WorkFlowState.java]"]
  node_activity_status["Activity status"]
  node_step_status["Step status<br/>[StepStatus.java]"]
end

subgraph group_persistence["State and definitions"]
  node_repository["Event repository"]
  node_event_db[("Event database")]
  node_definition_registry["Definition registry"]
  node_redis_registry["Redis definition registry"]
end

node_client(("Workflow client"))
node_http_service["HTTP service"]
node_redis[("Redis")]

node_client -->|"calls API"| node_controller
node_controller -->|"records and reads"| node_event_service
node_controller -->|"associates and loads"| node_definition_registry
node_controller -->|"starts workflow"| node_orchestrator
node_orchestrator -->|"loads and records"| node_event_service
node_orchestrator -->|"evaluates workflow"| node_decision_engine
node_decision_engine -->|"returns decision"| node_decision
node_decision_engine -->|"reads history"| node_state
node_decision_engine -->|"evaluates steps"| node_definition
node_decision_engine -->|"aggregates status"| node_activity_status
node_decision_engine -->|"checks timers"| node_timer_registry
node_orchestrator -->|"resolves inputs"| node_resolver
node_resolver -->|"reads outputs"| node_state
node_orchestrator -->|"publishes activity"| node_scheduled_event
node_worker -->|"receives event"| node_scheduled_event
node_worker -->|"dispatches activity"| node_handler
node_worker -->|"records outcome"| node_event_service
node_worker -->|"restarts workflow"| node_orchestrator
node_orchestrator -->|"registers timers"| node_timer_registry
node_http_handler -.->|"calls HTTP"| node_http_service
node_configuration -->|"registers definition"| node_definition
node_definition -->|"defines steps"| node_step
node_event_service -->|"reads and writes"| node_repository
node_repository -->|"persists events"| node_event_db
node_event_service -->|"creates events"| node_event
node_event_service -->|"builds state"| node_state
node_definition_registry -->|"implemented by"| node_redis_registry
node_redis_registry -->|"stores definitions"| node_redis

click node_controller "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/controller/WorkFlowController.java"
click node_orchestrator "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/service/WorkFlowOrchestrator.java"
click node_decision_engine "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/service/WorkFlowDecisionEngine.java"
click node_decision "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/service/WorkFlowDecision.java"
click node_resolver "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/resolver/VariableResolver.java"
click node_timer_registry "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/activity/ActivityTimerRegistry.java"
click node_event_service "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/service/WorkFlowEventService.java"
click node_scheduled_event "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/ActivityScheduledEvent.java"
click node_worker "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/activity/ActivityWorkerListener.java"
click node_handler "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/activity/ActivityHandler.java"
click node_http_handler "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/activity/HttpActivityHandler.java"
click node_configuration "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/registry/WorkflowConfiguration.java"
click node_definition "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/WorkflowDefinition.java"
click node_step "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/WorkflowStep.java"
click node_event "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/WorkFlowEvent.java"
click node_state "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/WorkFlowState.java"
click node_activity_status "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/enums/ActivityStatus.java"
click node_step_status "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/model/enums/StepStatus.java"
click node_repository "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/repository/WorkFlowEventRepository.java"
click node_definition_registry "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/registry/WorkflowDefinitionRegistry.java"
click node_redis_registry "https://github.com/peekayyychu/workflow-engine/blob/main/src/main/java/com/engine/registry/RedisWorkflowDefinitionRegistry.java"

classDef toneNeutral fill:#f8fafc,stroke:#334155,stroke-width:1.5px,color:#0f172a
classDef toneBlue fill:#dbeafe,stroke:#2563eb,stroke-width:1.5px,color:#172554
classDef toneAmber fill:#fef3c7,stroke:#d97706,stroke-width:1.5px,color:#78350f
classDef toneMint fill:#dcfce7,stroke:#16a34a,stroke-width:1.5px,color:#14532d
classDef toneRose fill:#ffe4e6,stroke:#e11d48,stroke-width:1.5px,color:#881337
classDef toneIndigo fill:#e0e7ff,stroke:#4f46e5,stroke-width:1.5px,color:#312e81
classDef toneTeal fill:#ccfbf1,stroke:#0f766e,stroke-width:1.5px,color:#134e4a
class node_controller,node_client toneBlue
class node_orchestrator,node_decision_engine,node_decision,node_resolver,node_timer_registry,node_event_service,node_redis toneAmber
class node_scheduled_event,node_worker,node_handler,node_http_handler toneMint
class node_configuration,node_definition,node_step,node_event,node_state,node_activity_status,node_step_status toneRose
class node_repository,node_event_db,node_definition_registry,node_redis_registry,node_http_service toneIndigo
```

</details>
