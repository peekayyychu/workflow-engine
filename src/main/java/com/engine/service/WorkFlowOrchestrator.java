package com.engine.service;

import java.util.function.Supplier;

import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.request.WorkFlowStartRequest;
import com.engine.service.WorkflowCommands.ActivityResult;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class WorkFlowOrchestrator {
    private final WorkflowValidator validator;
    private final WorkflowCommands commands;

    public WorkFlowEvent start(String workflowId, WorkFlowStartRequest request) {
        String input = validator.validate(workflowId, request);
        return retryConflict(() -> commands.start(workflowId, request.definition(), input));
    }

    public void processWorkFlow(String workflowId) {
        retryConflict(() -> {
            commands.resume(workflowId);
            return null;
        });
    }

    public WorkFlowEvent callback(String workflowId, String stepId, int attempt, boolean success, String payload) {
        var result = new ActivityResult(stepId, attempt, StepType.EXTERNAL, null, success, true, payload);
        return retryConflict(() -> commands.accept(workflowId, result))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "No pending external callback for this step and attempt"));
    }

    public boolean workerResult(String workflowId, String stepId, int attempt, String leaseToken,
            boolean success, boolean retryable, String payload) {
        var result = new ActivityResult(stepId, attempt, StepType.INTERNAL, leaseToken, success, retryable, payload);
        return retryConflict(() -> commands.accept(workflowId, result)).isPresent();
    }

    // Retry outside the transaction so the command reloads committed history on each attempt.
    private <T> T retryConflict(Supplier<T> command) {
        for (int attempt = 1; ; attempt++) {
            try {
                return command.get();
            } catch (ConcurrencyFailureException conflict) {
                if (attempt == 3) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Workflow changed concurrently", conflict);
                }
            }
        }
    }
}
