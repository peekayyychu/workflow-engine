package com.engine.repository;

import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class WorkflowSummaryRepository {
    private final JdbcTemplate jdbc;

    public record Summary(String workflowId, String status, int totalEvents,
            Instant startedAt, Instant lastUpdated, String stepType) {}

    public List<Summary> recent() {
        // The instance version points to the last committed event. Limit before reading snapshots.
        return jdbc.query("""
                WITH recent AS (
                    SELECT e.id, e.workflow_id, e.timestamp AS started_at, i.version, i.status, i.definition_version
                    FROM workflow_event e
                    JOIN workflow_instance i USING (workflow_id)
                    WHERE e.sequence_number = 1
                    ORDER BY e.id DESC
                    LIMIT 100
                )
                SELECT r.workflow_id, r.status, r.version, r.started_at, last_event.timestamp,
                       (SELECT step->>'type' FROM jsonb_array_elements(d.snapshot::jsonb->'steps') step
                        WHERE step->>'stepId' = last_event.activity_name) AS step_type
                FROM recent r
                JOIN workflow_event last_event ON last_event.workflow_id = r.workflow_id
                    AND last_event.sequence_number = r.version
                LEFT JOIN workflow_definition d ON d.workflow_id = r.workflow_id
                    AND d.version = r.definition_version AND r.status = 'RUNNING'
                ORDER BY r.id DESC
                """, (rs, row) -> new Summary(rs.getString("workflow_id"), rs.getString("status"),
                rs.getInt("version"), rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("timestamp").toInstant(), rs.getString("step_type")));
    }
}
