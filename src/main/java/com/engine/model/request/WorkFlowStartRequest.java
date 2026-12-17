package com.engine.model.request;

import java.util.Map;

import com.engine.model.WorkflowDefinition;

public record WorkFlowStartRequest(
    WorkflowDefinition definition,
    Map<String, Object> initialInput,
    String payload
) {
}
