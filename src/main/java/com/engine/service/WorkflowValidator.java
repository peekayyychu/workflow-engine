package com.engine.service;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import com.engine.activity.ActivityHandlerRegistry;
import com.engine.model.WorkflowStep;
import com.engine.model.request.WorkFlowStartRequest;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class WorkflowValidator {
    private static final Pattern STEP_ID = Pattern.compile("[a-zA-Z0-9_-]{1,255}");
    private final ActivityHandlerRegistry handlers;
    private final ObjectMapper mapper;

    public String validate(String workflowId, WorkFlowStartRequest request) {
        if (!StringUtils.hasText(workflowId) || workflowId.length() > 255) {
            throw invalid("workflowId must be nonblank and at most 255 characters");
        }
        if (request == null || request.definition() == null || request.definition().steps() == null
                || request.definition().steps().isEmpty()) {
            throw invalid("A definition with at least one step is required");
        }

        Set<String> ids = new HashSet<>();
        for (WorkflowStep step : request.definition().steps()) {
            if (step == null || step.stepId() == null || !STEP_ID.matcher(step.stepId()).matches()) {
                throw invalid("Each stepId must contain 1-255 letters, digits, underscores or hyphens");
            }
            if (!ids.add(step.stepId())) {
                throw invalid("Duplicate stepId " + step.stepId());
            }
            if (step.type() == null) {
                throw invalid("Missing type for " + step.stepId());
            }
            if (step.retryCount() < 0 || step.retryCount() > 100) {
                throw invalid("retryCount must be between 0 and 100 for " + step.stepId());
            }
            switch (step.type()) {
                case INTERNAL -> validateHandler(step);
                case TIMER -> validateTimer(step);
                case EXTERNAL -> {} // Only callbacks can finish these steps.
            }
        }

        if (StringUtils.hasText(request.payload())) {
            return request.payload();
        }
        try {
            return request.initialInput() == null ? "{}" : mapper.writeValueAsString(request.initialInput());
        } catch (JacksonException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot serialize initialInput", ex);
        }
    }

    private void validateHandler(WorkflowStep step) {
        if (!StringUtils.hasText(step.activityType()) || step.activityType().length() > 255) {
            throw invalid("Missing or invalid activityType for " + step.stepId());
        }
        try {
            handlers.validate(step.activityType(), step.defaultInput());
        } catch (IllegalArgumentException ex) {
            throw invalid("Invalid handler for " + step.stepId() + ": " + ex.getMessage());
        }
    }

    private void validateTimer(WorkflowStep step) {
        if (step.activityType() != null) {
            throw invalid("Timer " + step.stepId() + " cannot have an activityType");
        }
        Object duration = step.defaultInput().get("durationSeconds");
        if (!(duration instanceof Integer || duration instanceof Long)
                || ((Number) duration).longValue() <= 0 || ((Number) duration).longValue() > Integer.MAX_VALUE) {
            throw invalid("Timer " + step.stepId() + " needs integer durationSeconds between 1 and 2147483647");
        }
    }

    private ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
