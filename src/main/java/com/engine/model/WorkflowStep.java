package com.engine.model;

import java.util.Map;

public record WorkflowStep(
        String stepId,
        StepType type,
        String activityType,
        Map<String, Object> defaultInput,
        Integer retryCount
) {
    public WorkflowStep {
        if (defaultInput == null) {
            defaultInput = Map.of();
        }
        if (retryCount == null) {
            retryCount = 0;
        }
    }
}
