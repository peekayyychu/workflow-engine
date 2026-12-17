package com.engine.activity;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

@Component
public class ActivityHandlerRegistry {
    private final Map<String, ActivityHandler> handlers;

    public ActivityHandlerRegistry(List<ActivityHandler> handlers) {
        this.handlers = handlers.stream().collect(Collectors.toUnmodifiableMap(
                ActivityHandler::getActivityName, Function.identity()));
    }

    public void validate(String activityType, Map<String, Object> input) {
        require(activityType).validate(input);
    }

    ActivityHandler require(String activityType) {
        ActivityHandler handler = activityType == null ? null : handlers.get(activityType);
        if (handler == null) {
            throw new IllegalArgumentException("No handler registered for " + activityType);
        }
        return handler;
    }
}
