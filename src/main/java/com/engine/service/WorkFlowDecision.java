package com.engine.service;

import java.time.Instant;
import java.util.Map;

import com.engine.model.WorkflowStep;

public sealed interface WorkFlowDecision {
    record ScheduleActivity(WorkflowStep step, int attempt) implements WorkFlowDecision {}
    record ScheduleTimer(String stepId, Instant deadline) implements WorkFlowDecision {}
    record FireTimer(String stepId) implements WorkFlowDecision {}
    record CompleteWorkflow(Map<String, Object> output) implements WorkFlowDecision {}
    record FailWorkflow(String reason) implements WorkFlowDecision {}
    record Wait() implements WorkFlowDecision {}
}
