package com.engine.resolver;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.engine.exception.UnresolvedVariableException;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowState;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VariableResolverTests {
    private final VariableResolver resolver = new VariableResolver(new ObjectMapper());

    @Test
    void preservesJsonTypesAndInterpolatesMultipleReferencesInNestedInput() {
        var state = completed("""
                {"userId":42,"user":{"active":true,"name":"$5"}}
                """);
        var result = resolver.resolve(Map.of(
                "id", "${fetchUserData.userId}",
                "user", "${fetchUserData.user}",
                "body", List.of(Map.of("message", "Hello ${fetchUserData.user.name} #${fetchUserData.userId}"))
        ), state, "wf", "send");
        assertThat(result).containsEntry("id", 42)
                .containsEntry("user", Map.of("active", true, "name", "$5"))
                .containsEntry("body", List.of(Map.of("message", "Hello $5 #42")));
    }

    @Test
    void missingPathIdentifiesWorkflowConsumerAndMissingSegment() {
        assertThatThrownBy(() -> resolver.resolve(Map.of("id", "${fetchUserData.user.id}"),
                completed("{\"user\":{}}"), "wf", "send"))
                .isInstanceOf(UnresolvedVariableException.class)
                .hasMessageContainingAll("wf", "send", "${fetchUserData.user.id}", "'id'");
    }

    @Test
    void missingStepAndMalformedPayloadAreResolutionFailures() {
        var input = Map.<String, Object>of("id", "${fetchUserData.userId}");
        assertThatThrownBy(() -> resolver.resolve(input, new WorkFlowState(), "wf", "send"))
                .isInstanceOf(UnresolvedVariableException.class).hasMessageContaining("fetchUserData");
        assertThatThrownBy(() -> resolver.resolve(input, completed("malformed"), "wf", "send"))
                .isInstanceOf(UnresolvedVariableException.class).hasMessageContainingAll("send", "JSON");
    }

    private WorkFlowState completed(String payload) {
        var event = new WorkFlowEvent();
        event.setStepId("fetchUserData");
        event.setEventType(WorkFlowEvent.EventType.ACTIVITY_COMPLETED);
        event.setPayload(payload);
        var state = new WorkFlowState();
        state.setEvents(List.of(event));
        return state;
    }
}
