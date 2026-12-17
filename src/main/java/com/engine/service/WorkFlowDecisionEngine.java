package com.engine.service;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowState;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.service.WorkFlowDecision.*;

@Service
public class WorkFlowDecisionEngine {

    public WorkFlowDecision evaluateDecision(WorkflowDefinition definition, WorkFlowState state, Instant now) {
        Map<String, WorkFlowEvent> latestByStep = new HashMap<>();
        for (WorkFlowEvent event : state.getEvents()) {
            switch (event.getEventType()) {
                case WORKFLOW_COMPLETED, WORKFLOW_FAILED -> {
                    return new Wait();
                }
                case WORKFLOW_STARTED -> {}
                default -> latestByStep.put(event.getStepId(), event);
            }
        }

        Map<String, Object> outputs = new LinkedHashMap<>();
        for (WorkflowStep step : definition.steps()) {
            WorkFlowEvent latest = latestByStep.get(step.stepId());
            if (latest == null) {
                if (step.type() == StepType.TIMER) {
                    long duration = ((Number) step.defaultInput().get("durationSeconds")).longValue();
                    return new ScheduleTimer(step.stepId(), now.plusSeconds(duration));
                }
                return new ScheduleActivity(step, 1);
            }

            switch (latest.getEventType()) {
                case TIMER_STARTED -> {
                    return now.isBefore(latest.getDeadline()) ? new Wait() : new FireTimer(step.stepId());
                }
                case TIMER_FIRED -> {}
                case ACTIVITY_SCHEDULED -> {
                    return new Wait();
                }
                case ACTIVITY_COMPLETED -> outputs.put(step.stepId(), latest.getPayload() == null ? "{}" : latest.getPayload());
                case ACTIVITY_FAILED -> {
                    int attempt = latest.getAttempt();
                    if (Boolean.TRUE.equals(latest.getRetryable()) && attempt <= step.retryCount()) {
                        return new ScheduleActivity(step, attempt + 1);
                    }
                    return new FailWorkflow("Step " + step.stepId() + " failed on attempt " + attempt);
                }
                default -> throw new IllegalStateException("Unexpected step event " + latest.getEventType());
            }
        }
        return new CompleteWorkflow(outputs);
    }
}
