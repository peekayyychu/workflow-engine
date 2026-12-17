package com.engine.registry;

import com.engine.model.WorkflowDefinition;

public interface WorkflowDefinitionRegistry {
    void registerTemplate(String definitionKey, WorkflowDefinition definition);
    WorkflowDefinition getTemplate(String definitionKey);

    void createInstance(String workflowId, WorkflowDefinition definition);
    WorkflowDefinition getForInstance(String workflowId, int version, String expectedHash);
}
