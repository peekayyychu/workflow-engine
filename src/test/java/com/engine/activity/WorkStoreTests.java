package com.engine.activity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.engine.activity.WorkStore.Outcome;
import com.engine.activity.WorkStore.Task;

@SpringBootTest(properties = {"workflow.polling.enabled=false", "workflow.api.password=test-api-password"})
@Transactional
class WorkStoreTests {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WorkStore store;

    @BeforeEach
    void isolateQueue() {
        // Keep the production indexes and constraints, but never claim unrelated tasks.
        jdbc.execute("create temporary table activity_task (like activity_task including all) on commit drop");
        jdbc.execute("create temporary table workflow_timer (like workflow_timer including all) on commit drop");
    }

    @Test
    void expiredLeaseIsFencedAndSavedResultSurvivesReclaim() {
        store.enqueue("flow", "charge", 1, "PAY", "{}");
        Task first = store.claim().orElseThrow();
        assertThat(store.claim()).isEmpty();
        expireLease();
        Outcome result = new Outcome(true, false, "{\"paid\":true}");
        assertThat(store.saveOutcome(first, result)).isFalse();
        Task second = store.claim().orElseThrow();
        assertThat(second.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(second.idempotencyKey()).isEqualTo(first.idempotencyKey());
        assertThat(store.finish("flow", "charge", 1, first.leaseToken())).isFalse();
        assertThat(store.saveOutcome(second, result)).isTrue();
        expireLease();
        Task recovered = store.claim().orElseThrow();
        assertThat(recovered.outcome()).isEqualTo(result);
        assertThat(store.finish("flow", "charge", 1, recovered.leaseToken())).isTrue();
        assertThat(store.finish("flow", "charge", 1, recovered.leaseToken())).isFalse();
        assertThat(store.claim()).isEmpty();
    }

    private void expireLease() {
        jdbc.update("update activity_task set lease_until = statement_timestamp() - interval '1 second'");
    }

    @Test
    void backoffIsBoundedAndRetriesKeepTheSameEffectKey() {
        store.enqueue("flow", "charge", 1, "PAY", "{}");
        Task first = store.claim().orElseThrow();
        store.finish("flow", "charge", 1, first.leaseToken());
        store.enqueue("flow", "charge", 2, "PAY", "{}");
        assertThat(store.claim()).isEmpty();
        jdbc.update("update activity_task set available_at = statement_timestamp() where attempt = 2");
        assertThat(store.claim().orElseThrow().idempotencyKey()).isEqualTo(first.idempotencyKey());
        assertThat(WorkStore.delaySeconds(1)).isZero();
        assertThat(WorkStore.delaySeconds(3)).isEqualTo(2);
        assertThat(WorkStore.delaySeconds(100)).isEqualTo(32);
    }

    @Test
    void deadlineSurvivesEarlyPollAndFiresExactlyOnce() {
        Instant deadline = Instant.parse("2026-01-01T12:00:00Z");
        store.scheduleTimer("flow", "wait", deadline);
        assertThat(store.fireTimer("flow", "wait", deadline.minusSeconds(1))).isFalse();
        assertThat(store.dueTimers(deadline)).containsExactly("flow");
        assertThat(store.fireTimer("flow", "wait", deadline)).isTrue();
        assertThat(store.fireTimer("flow", "wait", deadline.plusSeconds(1))).isFalse();
        assertThat(store.dueTimers(deadline.plusSeconds(1))).isEmpty();
    }
}
