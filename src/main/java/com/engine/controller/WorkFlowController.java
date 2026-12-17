package com.engine.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowState;
import com.engine.model.request.WorkFlowStartRequest;
import com.engine.service.WorkFlowEventService;
import com.engine.service.WorkFlowOrchestrator;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/workflows/{workflowId}")
@RequiredArgsConstructor
public class WorkFlowController {
    private final WorkFlowEventService events;
    private final WorkFlowOrchestrator orchestrator;

    @PostMapping("/start")
    public WorkFlowEvent startWorkflow(@PathVariable String workflowId, @RequestBody WorkFlowStartRequest request) {
        return orchestrator.start(workflowId, request);
    }

    @PostMapping("/resume")
    public void resumeWorkflow(@PathVariable String workflowId) {
        orchestrator.processWorkFlow(workflowId);
    }

    @GetMapping("/history")
    public List<WorkFlowEvent> getWorkflowHistory(@PathVariable String workflowId) {
        return events.getEventsByWorkflowId(workflowId);
    }

    @GetMapping("/state")
    public WorkFlowState getWorkflowState(@PathVariable String workflowId) {
        return events.getWorkFlowState(workflowId);
    }

    @PostMapping("/activity/{stepId}/complete")
    public WorkFlowEvent completeActivity(@PathVariable String workflowId, @PathVariable String stepId,
            @RequestParam int attempt, @RequestBody(required = false) JsonNode payload) {
        String output = payload == null || payload.isNull() ? "{}" : payload.toString();
        return orchestrator.callback(workflowId, stepId, attempt, true, output);
    }

    @PostMapping("/activity/{stepId}/fail")
    public WorkFlowEvent failActivity(@PathVariable String workflowId, @PathVariable String stepId,
            @RequestParam int attempt, @RequestBody String payload) {
        return orchestrator.callback(workflowId, stepId, attempt, false, payload);
    }
}
