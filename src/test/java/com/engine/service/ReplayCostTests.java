package com.engine.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.repository.WorkFlowEventRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@EnabledIfSystemProperty(named = "measureReplay", matches = "true")
class ReplayCostTests {
    private final WorkFlowEventService projection = new WorkFlowEventService(mock(WorkFlowEventRepository.class));
    private final WorkFlowDecisionEngine engine = new WorkFlowDecisionEngine();

    @ParameterizedTest
    @ValueSource(ints = {10, 100, 1000, 10000})
    void measureInMemoryProjectionAndDecision(int steps) {
        List<WorkflowStep> definitionSteps = new ArrayList<>();
        List<WorkFlowEvent> history = new ArrayList<>();
        history.add(event(1, WorkFlowEvent.EventType.WORKFLOW_STARTED, null));
        for (int i = 0; i < steps; i++) {
            String id = "s" + i;
            definitionSteps.add(new WorkflowStep(id, StepType.EXTERNAL, null, Map.of(), 0));
            history.add(event(history.size() + 1, WorkFlowEvent.EventType.ACTIVITY_SCHEDULED, id));
            history.add(event(history.size() + 1, WorkFlowEvent.EventType.ACTIVITY_COMPLETED, id));
        }
        var definition = new WorkflowDefinition(definitionSteps);
        long[] samples = new long[21];
        for (int i = -5; i < samples.length; i++) {
            long start = System.nanoTime();
            var decision = engine.evaluateDecision(definition, projection.project(history), Instant.EPOCH);
            long elapsed = System.nanoTime() - start;
            assertThat(((WorkFlowDecision.CompleteWorkflow) decision).output()).hasSize(steps);
            if (i >= 0) {
                samples[i] = elapsed;
            }
        }
        Arrays.sort(samples);
        System.out.printf("In-memory replay of %d events, median %.3f ms%n",
                history.size(), samples[samples.length / 2] / 1_000_000.0);
    }

    private WorkFlowEvent event(int sequence, WorkFlowEvent.EventType type, String stepId) {
        return new WorkFlowEvent(null, "measure", sequence, type, "{}", Instant.EPOCH, stepId,
                stepId == null ? null : 1, null, null);
    }
}
