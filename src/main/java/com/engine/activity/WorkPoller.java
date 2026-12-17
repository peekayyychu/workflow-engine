package com.engine.activity;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.engine.service.WorkFlowOrchestrator;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "workflow.polling.enabled", matchIfMissing = true, havingValue = "true")
public class WorkPoller {
    private final ActivityWorker worker;
    private final WorkStore store;
    private final WorkFlowOrchestrator commands;
    private final Clock clock;

    @Scheduled(fixedDelayString = "${workflow.polling.delay-ms:250}")
    public void pollTasks() {
        worker.runOnce();
    }

    @Scheduled(fixedDelayString = "${workflow.polling.delay-ms:250}")
    public void pollTimers() {
        for (String workflowId : store.dueTimers(clock.instant())) {
            try {
                commands.processWorkFlow(workflowId);
            } catch (RuntimeException failure) {
                log.warn("Timer processing failed for workflow {}", workflowId, failure);
            }
        }
    }
}
