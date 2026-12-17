package com.engine.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.engine.activity.WorkStore.Outcome;
import com.engine.activity.WorkStore.Task;
import com.engine.service.WorkFlowOrchestrator;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.json.JsonMapper;

class ActivityWorkerTests {
    private final WorkStore store = mock(WorkStore.class);
    private final WorkFlowOrchestrator commands = mock(WorkFlowOrchestrator.class);
    private final ActivityHandler handler = mock(ActivityHandler.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final Task task = new Task("w", "email", 1, "EMAIL", "{}", "stable", "token", null);
    private final Outcome success = new Outcome(true, false, "{\"sent\":true}");
    private ActivityHandlerRegistry registry;

    @BeforeEach
    void setup() {
        when(handler.getActivityName()).thenReturn("EMAIL");
        registry = new ActivityHandlerRegistry(List.of(handler));
        when(store.claim()).thenReturn(Optional.of(task));
    }

    private ActivityWorker worker() {
        return new ActivityWorker(store, registry, commands, JsonMapper.builder().build(), metrics);
    }

    @Test
    void rejectsDuplicateAndUnknownHandlers() {
        assertThatThrownBy(() -> new ActivityHandlerRegistry(List.of(handler, handler)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("EMAIL");
        assertThatThrownBy(() -> registry.validate("MISSING", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MISSING");
    }

    @Test
    void retriesOnlyTheWriteAfterSuccessfulEffect() throws Exception {
        when(handler.execute(Map.of(), "stable")).thenReturn(Map.of("sent", true));
        when(store.saveOutcome(task, success))
                .thenThrow(new DataAccessResourceFailureException("offline")).thenReturn(true);
        ActivityWorker worker = worker();
        assertThatThrownBy(worker::runOnce).isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(commands);
        worker.runOnce();
        verify(store).claim();
        verify(handler).execute(Map.of(), "stable");
        verify(store, times(2)).saveOutcome(task, success);
        verify(commands).workerResult("w", "email", 1, "token", true, false, success.payload());
        assertThat(metrics.get("workflow.task.latency").timer().count()).isEqualTo(1);
    }

    @Test
    void reclaimedPersistedOutcomeBypassesHandler() throws Exception {
        Task recovered = new Task("w", "email", 1, "EMAIL", "{}", "stable", "new-token", success);
        when(store.claim()).thenReturn(Optional.of(recovered));
        worker().runOnce();
        verify(handler, never()).execute(Map.of(), "stable");
        verify(commands).workerResult("w", "email", 1, "new-token", true, false, success.payload());
    }

    @Test
    void interruptionLeavesWorkToBeReclaimedAndRestoresInterruptStatus() throws Exception {
        when(handler.execute(Map.of(), "stable")).thenThrow(new InterruptedException());
        try {
            worker().runOnce();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(commands);
        verify(store, never()).saveOutcome(any(), any());
    }

    @Test
    void onlyTransientErrorsAreRetryable() throws Exception {
        when(handler.execute(Map.of(), "stable"))
                .thenThrow(new HttpTimeoutException("temporary"), new IllegalArgumentException("bad input"));
        when(store.saveOutcome(eq(task), any()))
                .thenReturn(true);
        ActivityWorker worker = worker();
        worker.runOnce();
        worker.runOnce();
        verify(commands).workerResult("w", "email", 1, "token", false, true,
                "{\"error\":\"HttpTimeoutException\"}");
        verify(commands).workerResult("w", "email", 1, "token", false, false,
                "{\"error\":\"IllegalArgumentException\"}");
    }
}
