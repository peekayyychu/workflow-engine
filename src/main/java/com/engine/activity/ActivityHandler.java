package com.engine.activity;

import java.util.Map;

public interface ActivityHandler {

    String getActivityName();

    default void validate(Map<String, Object> input) {}

    // Delivery is at least once. Reuse this key across all attempts of the same step.
    Map<String, Object> execute(Map<String, Object> inputPayload, String idempotencyKey) throws Exception;
}
