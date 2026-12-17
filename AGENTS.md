# Repository Guidelines

## Project Structure

The Java 21 Spring Boot application starts in `src/main/java/com/engine/WorkflowEngineApplication.java`. Within `com.engine`:

- `controller/` exposes the workflow API. `service/` reconstructs state from events, evaluates decisions, and orchestrates execution.
- `activity/` contains handlers, the worker listener, and timers. `resolver/` resolves step inputs.
- `model/` defines events, state, and requests. `repository/` persists events in PostgreSQL. `registry/` manages workflow definitions in Redis.

Local settings live in `src/main/resources/application.properties`. See `README.md` for the architecture diagram and `flow.mmd` for the workflow diagram source.

## CodeGraph

Use CodeGraph before code reviews and changes. Run `codegraph status` from the root. If stale, run `codegraph sync`.

- Trace calls with `codegraph callers processWorkFlow` and `codegraph callees processWorkFlow`.
- Check `codegraph impact evaluateDecision` and `codegraph implementations ActivityHandler`.
- After edits, sync and run `codegraph affected <file>`. Verify Spring wiring, listeners, and transactions in source. Always run relevant tests.

## Build, Test, and Run

Use JDK 21 and Docker Compose. Run these commands from the repository root in PowerShell. On macOS or Linux, substitute `./mvnw` for `.\mvnw.cmd`.

- `docker compose up -d postgres redis` starts PostgreSQL on port 5432 and Redis on 6379. Wait for both before running Spring context tests.
- `.\mvnw.cmd test` runs the Java tests.
- `.\mvnw.cmd clean package` runs tests and builds the executable JAR in `target/`.
- `.\mvnw.cmd spring-boot:run` starts the API at `http://localhost:8081/api/v1/workflows`.

## Coding Style

Use four spaces for new Java code and preserve surrounding indentation when editing. Use PascalCase for classes and lowerCamelCase for methods and fields. Preserve existing spellings such as `WorkFlowOrchestrator` and `WorkflowDefinition`. Follow the service classes' constructor injection pattern with `final` fields and Lombok's `@RequiredArgsConstructor`. Maven configures no formatter or linter.

## Testing Guidelines

Place JUnit Jupiter tests under `src/test/java/com/engine/` and use the `*Tests.java` suffix. Reserve `@SpringBootTest` for tests that need the application context. Cover retry and failure paths when changing workflow decisions. No coverage threshold is configured.

With the API running and Python's `requests` installed, run `python tests/test_runner.py` in another terminal. Inspect `errors.log` and `api_responses.log` for HTTP failures even if the script exits successfully. It replaces these files in the current directory.

## Commits and Pull Requests

Recent commits use short, plain-language subjects without a fixed prefix. Name the behavior changed, for example `Fix retry scheduling after activity failure`. In pull requests, describe the workflow impact, link related issues, and list tests run. Include sample responses for API changes.
