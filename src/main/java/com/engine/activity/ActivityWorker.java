package com.engine.activity;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLException;

import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;

import com.engine.activity.WorkStore.Outcome;
import com.engine.activity.WorkStore.Task;
import com.engine.service.WorkFlowOrchestrator;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class ActivityWorker {
    private final WorkStore store;
    private final ActivityHandlerRegistry handlers;
    private final WorkFlowOrchestrator commands;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private PendingWrite pending;

    private record PendingWrite(Task task, Outcome outcome) {}

    // One active lease per worker. Keep the effect result across polls if the first write fails.
    public synchronized boolean runOnce() {
        if (pending == null) {
            Task task = store.claim().orElse(null);
            if (task == null) {
                return false;
            }
            if (task.outcome() != null) {
                return deliver(task, task.outcome());
            }
            try {
                pending = new PendingWrite(task, execute(task));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false; // Leave the lease to expire without consuming an activity attempt.
            }
        }

        PendingWrite write = pending;
        boolean saved = store.saveOutcome(write.task(), write.outcome());
        pending = null;
        return saved && deliver(write.task(), write.outcome());
    }

    private boolean deliver(Task task, Outcome outcome) {
        return commands.workerResult(task.workflowId(), task.stepId(), task.attempt(), task.leaseToken(),
                outcome.success(), outcome.retryable(), outcome.payload());
    }

    private Outcome execute(Task task) throws InterruptedException {
        if (task.attempt() > 1) {
            metrics.counter("workflow.task.retries").increment();
        }
        Timer.Sample sample = Timer.start(metrics);
        try {
            ActivityHandler handler = handlers.require(task.activityType());
            Map<String, Object> input = mapper.readValue(task.inputJson(), new TypeReference<>() {});
            Map<String, Object> result = handler.execute(input, task.idempotencyKey());
            return new Outcome(true, false, mapper.writeValueAsString(result == null ? Map.of() : result));
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            boolean transientFailure = failure instanceof IOException && !(failure instanceof SSLException)
                    || failure instanceof TimeoutException || failure instanceof TransientDataAccessException;
            // Do not expose remote responses, credentials or connection details in workflow history.
            String payload = mapper.writeValueAsString(Map.of("error", failure.getClass().getSimpleName()));
            return new Outcome(false, transientFailure, payload);
        } finally {
            sample.stop(metrics.timer("workflow.task.latency"));
        }
    }
}
