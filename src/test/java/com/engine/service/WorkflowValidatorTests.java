package com.engine.service;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.engine.activity.ActivityHandler;
import com.engine.activity.ActivityHandlerRegistry;
import com.engine.model.StepType;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.model.request.WorkFlowStartRequest;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.*;

class WorkflowValidatorTests {
    private final WorkflowStep external = new WorkflowStep("review", StepType.EXTERNAL, null, null, 0);
    private final WorkflowValidator validator = new WorkflowValidator(new ActivityHandlerRegistry(List.of()), new ObjectMapper());

    @Test
    void missingRetryCountAndInputDeserializeAsNoRetriesAndEmptyInput() {
        var request = new ObjectMapper().readValue("""
                {"definition":{"steps":[{"stepId":"review","type":"EXTERNAL"}]}}
                """, WorkFlowStartRequest.class);
        assertThat(request.definition().steps()).containsExactly(external);
        assertThat(validator.validate("wf", request)).isEqualTo("{}");
    }

    @Test
    void usesNonblankPayloadThenInitialInputThenEmptyObject() {
        var definition = request(external).definition();
        var initial = Map.<String, Object>of("id", 7);
        assertThat(validator.validate("wf", new WorkFlowStartRequest(definition, initial, "raw"))).isEqualTo("raw");
        assertThat(validator.validate("wf", new WorkFlowStartRequest(definition, initial, " "))).isEqualTo("{\"id\":7}");
        assertThat(validator.validate("wf", request(external))).isEqualTo("{}");
        assertThat(external.defaultInput()).isEmpty();
    }

    @Test
    void validatesOnlyInternalHandlers() {
        var handler = mock(ActivityHandler.class);
        when(handler.getActivityName()).thenReturn("KNOWN");
        var registered = new WorkflowValidator(new ActivityHandlerRegistry(List.of(handler)), new ObjectMapper());
        var internal = new WorkflowStep("run", StepType.INTERNAL, "KNOWN", Map.of("x", 2), 0);
        registered.validate("wf", request(external, internal, timer(1)));
        verify(handler).validate(internal.defaultInput());
        assertInvalid("wf", request(internal));
    }

    @Test
    void rejectsMissingIdsAndInvalidDefinitions() {
        assertInvalid(" ", request(external));
        assertInvalid("wf", null);
        assertInvalid("wf", new WorkFlowStartRequest(null, null, null));
        assertInvalid("wf", new WorkFlowStartRequest(new WorkflowDefinition(null), null, null));
        assertInvalid("wf", request());
        assertInvalid("wf", request((WorkflowStep) null));
        assertInvalid("wf", request(external, external));
        assertInvalid("wf", request(new WorkflowStep("bad.id", StepType.EXTERNAL, null, null, 0)));
        assertInvalid("wf", request(new WorkflowStep("wait", null, null, null, 0)));
        assertInvalid("wf", request(new WorkflowStep("wait", StepType.INTERNAL, null, null, 0)));
        assertInvalid("wf", request(new WorkflowStep("wait", StepType.TIMER, null, null, 0)));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 101})
    void rejectsInvalidRetryCounts(int retries) {
        assertInvalid("wf", request(new WorkflowStep("review", StepType.EXTERNAL, null, null, retries)));
    }

    @Test
    void rejectsInvalidTimerDurations() {
        for (Object invalid : List.of(0, -1, 0.5, "10", Long.MAX_VALUE)) {
            assertInvalid("wf", request(timer(invalid)));
        }
    }

    private WorkflowStep timer(Object seconds) {
        return new WorkflowStep("pause", StepType.TIMER, null, Map.of("durationSeconds", seconds), 0);
    }

    private WorkFlowStartRequest request(WorkflowStep... steps) {
        return new WorkFlowStartRequest(new WorkflowDefinition(Arrays.asList(steps)), null, null);
    }

    private void assertInvalid(String id, WorkFlowStartRequest request) {
        assertThatExceptionOfType(ResponseStatusException.class)
                .isThrownBy(() -> validator.validate(id, request))
                .satisfies(error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
