package com.engine.activity;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class WorkStore {
    private final JdbcTemplate jdbc;
    private final MeterRegistry metrics;

    public record Outcome(boolean success, boolean retryable, String payload) {}
    public record Task(String workflowId, String stepId, int attempt, String activityType,
                       String inputJson, String idempotencyKey, String leaseToken, Outcome outcome) {}

    // Called inside the transaction appending ACTIVITY_SCHEDULED.
    public void enqueue(String workflowId, String stepId, int attempt, String activityType, String inputJson) {
        String key = UUID.nameUUIDFromBytes((workflowId + '\0' + stepId).getBytes(StandardCharsets.UTF_8)).toString();
        jdbc.update("""
                INSERT INTO activity_task
                    (workflow_id, step_id, attempt, activity_type, input_json, idempotency_key, available_at)
                VALUES (?, ?, ?, ?, ?, ?, statement_timestamp() + ? * interval '1 second')
                """, workflowId, stepId, attempt, activityType, inputJson, key, delaySeconds(attempt));
    }

    static int delaySeconds(int attempt) {
        return attempt == 1 ? 0 : 1 << Math.min(5, attempt - 2);
    }

    // A single statement acquires the lease. No connection or lock is held during the effect.
    public Optional<Task> claim() {
        return jdbc.query("""
                WITH candidate AS (
                    SELECT workflow_id, step_id, attempt FROM activity_task
                    WHERE finished_at IS NULL AND available_at <= statement_timestamp()
                      AND (lease_until IS NULL OR lease_until <= statement_timestamp())
                    ORDER BY available_at, workflow_id, step_id, attempt
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE activity_task t
                SET lease_token = gen_random_uuid()::text, lease_until = statement_timestamp() + interval '30 seconds'
                FROM candidate c
                WHERE (t.workflow_id, t.step_id, t.attempt) = (c.workflow_id, c.step_id, c.attempt)
                RETURNING t.*
                """, (rs, row) -> {
            Boolean success = rs.getObject("success", Boolean.class);
            Outcome outcome = success == null ? null :
                    new Outcome(success, rs.getBoolean("retryable"), rs.getString("payload"));
            return new Task(rs.getString("workflow_id"), rs.getString("step_id"), rs.getInt("attempt"),
                    rs.getString("activity_type"), rs.getString("input_json"), rs.getString("idempotency_key"),
                    rs.getString("lease_token"), outcome);
        }).stream().findFirst();
    }

    // Commit separately from workerResult so command retries can skip the external effect.
    public boolean saveOutcome(Task task, Outcome outcome) {
        return jdbc.update("""
                UPDATE activity_task SET success = ?, retryable = ?, payload = ?
                WHERE workflow_id = ? AND step_id = ? AND attempt = ? AND lease_token = ?
                  AND lease_until > statement_timestamp() AND finished_at IS NULL
                """, outcome.success(), outcome.retryable(), outcome.payload(),
                task.workflowId(), task.stepId(), task.attempt(), task.leaseToken()) == 1;
    }

    // The command transaction must append the result event only if it wins this update.
    public boolean finish(String workflowId, String stepId, int attempt, String leaseToken) {
        return jdbc.update("""
                UPDATE activity_task SET finished_at = statement_timestamp(), lease_until = NULL, lease_token = NULL
                WHERE workflow_id = ? AND step_id = ? AND attempt = ? AND lease_token = ?
                  AND lease_until > statement_timestamp() AND finished_at IS NULL
                """, workflowId, stepId, attempt, leaseToken) == 1;
    }

    public void scheduleTimer(String workflowId, String stepId, Instant deadline) {
        jdbc.update("INSERT INTO workflow_timer (workflow_id, step_id, deadline) VALUES (?, ?, ?)",
                workflowId, stepId, Timestamp.from(deadline));
    }

    public List<String> dueTimers(Instant now) {
        return jdbc.queryForList("""
                SELECT workflow_id FROM workflow_timer WHERE fired_at IS NULL AND deadline <= ?
                ORDER BY deadline LIMIT 100
                """, String.class, Timestamp.from(now));
    }

    public boolean fireTimer(String workflowId, String stepId, Instant now) {
        Timestamp time = Timestamp.from(now);
        List<Instant> fired = jdbc.query("""
                UPDATE workflow_timer SET fired_at = ?
                WHERE workflow_id = ? AND step_id = ? AND fired_at IS NULL AND deadline <= ?
                RETURNING deadline
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), time, workflowId, stepId, time);
        if (fired.isEmpty()) {
            return false;
        }
        metrics.timer("workflow.timer.overdue").record(Duration.between(fired.getFirst(), now));
        return true;
    }
}
