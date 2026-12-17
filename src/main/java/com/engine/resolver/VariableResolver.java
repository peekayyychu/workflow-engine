package com.engine.resolver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.engine.exception.UnresolvedVariableException;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowEvent.EventType;
import com.engine.model.WorkFlowState;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class VariableResolver {
    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([a-zA-Z0-9_-]+)\\.([^}]+)\\}");

    private final ObjectMapper objectMapper;

    public Map<String, Object> resolve(Map<String, Object> rawInput, WorkFlowState state,
                                       String workflowId, String currentStep) {
        Map<String, Object> result = new LinkedHashMap<>();
        rawInput.forEach((key, value) -> result.put(key, resolveValue(value, state, workflowId, currentStep)));
        return result;
    }

    private Object resolveValue(Object value, WorkFlowState state, String workflowId, String currentStep) {
        return switch (value) {
            case Map<?, ?> map -> {
                Map<String, Object> result = new LinkedHashMap<>();
                map.forEach((key, child) -> result.put((String) key, resolveValue(child, state, workflowId, currentStep)));
                yield result;
            }
            case List<?> list -> list.stream().map(item -> resolveValue(item, state, workflowId, currentStep)).toList();
            case String input -> resolveString(input, state, workflowId, currentStep);
            case null, default -> value;
        };
    }

    private Object resolveString(String input, WorkFlowState state, String workflowId, String currentStep) {
        Matcher matcher = EXPRESSION.matcher(input);
        if (matcher.matches()) {
            return extractFromHistory(matcher, state, workflowId, currentStep);
        }

        StringBuilder output = new StringBuilder();
        matcher.reset();
        while (matcher.find()) {
            Object value = extractFromHistory(matcher, state, workflowId, currentStep);
            matcher.appendReplacement(output, Matcher.quoteReplacement(String.valueOf(value)));
        }
        return matcher.appendTail(output).toString();
    }

    private Object extractFromHistory(Matcher matcher, WorkFlowState state, String workflowId, String currentStep) {
        String expression = matcher.group();
        String stepId = matcher.group(1);
        WorkFlowEvent completed = state.getEvents().stream()
                .filter(event -> event.getEventType() == EventType.ACTIVITY_COMPLETED)
                .filter(event -> stepId.equals(event.getStepId()))
                .findFirst()
                .orElseThrow(() -> new UnresolvedVariableException(workflowId, currentStep, expression,
                        "Step '" + stepId + "' has not completed or does not exist"));

        if (completed.getPayload() == null) {
            throw new UnresolvedVariableException(workflowId, currentStep, expression,
                    "Step '" + stepId + "' has no output");
        }
        JsonNode current;
        try {
            current = objectMapper.readTree(completed.getPayload());
        } catch (JacksonException e) {
            throw new UnresolvedVariableException(workflowId, currentStep, expression,
                    "Invalid JSON output from step '" + stepId + "'", e);
        }

        for (String segment : matcher.group(2).split("\\.", -1)) {
            current = current.path(segment);
            if (current.isMissingNode()) {
                throw new UnresolvedVariableException(workflowId, currentStep, expression,
                        "Missing property '" + segment + "' in output from step '" + stepId + "'");
            }
        }
        return objectMapper.convertValue(current, Object.class);
    }
}
