package com.engine.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowEvent.EventType;
import com.engine.model.WorkFlowState;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.repository.WorkFlowEventRepository;
import com.engine.service.WorkFlowDecision.*;

import static com.engine.model.WorkFlowEvent.EventType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class WorkflowReplayTests {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final WorkflowStep CUSTOMER = new WorkflowStep("fetchCustomer", StepType.INTERNAL, "HTTP_CALL", Map.of(), 1);
    private static final WorkflowStep ORDERS = new WorkflowStep("fetchOrders", StepType.INTERNAL, "HTTP_CALL", Map.of(), 1);
    private final WorkFlowEventService events = new WorkFlowEventService(mock(WorkFlowEventRepository.class));
    private final WorkFlowDecisionEngine engine = new WorkFlowDecisionEngine();

    @Test
    void replayUsesStoredDeadlineAndAdvancesOnceFired() {
        var timer = new WorkflowStep("pause", StepType.TIMER, null, Map.of("durationSeconds", 10), 0);
        var definition = new WorkflowDefinition(List.of(timer, CUSTOMER));
        var start = event(WORKFLOW_STARTED, null, null);
        assertThat(engine.evaluateDecision(definition, project(start), NOW))
                .isEqualTo(new ScheduleTimer("pause", NOW.plusSeconds(10)));

        var started = event(TIMER_STARTED, "pause", null);
        Instant deadline = NOW.plusSeconds(15);
        started.setDeadline(deadline);
        var pending = project(start, started);
        assertThat(pending.getPendingTimers()).containsExactly("pause");
        assertThat(engine.evaluateDecision(definition, pending, deadline.minusNanos(1))).isEqualTo(new Wait());
        assertThat(engine.evaluateDecision(definition, pending, deadline)).isEqualTo(new FireTimer("pause"));
        assertThat(engine.evaluateDecision(definition, pending, deadline.plusSeconds(1))).isEqualTo(new FireTimer("pause"));

        var fired = project(start, started, event(TIMER_FIRED, "pause", null));
        assertThat(fired.getPendingTimers()).isEmpty();
        assertThat(fired.getCompletedList()).containsExactly("pause");
        assertThat(engine.evaluateDecision(definition, fired, deadline)).isEqualTo(new ScheduleActivity(CUSTOMER, 1));
    }

    @Test
    void externalStepWithTimerLikeNameAndInputWaitsForCallbackAndAcceptsEmptyOutput() {
        var external = new WorkflowStep("TIMER", StepType.EXTERNAL, null, Map.of("durationSeconds", 2), 0);
        var definition = new WorkflowDefinition(List.of(external));
        var start = event(WORKFLOW_STARTED, null, null);
        assertThat(engine.evaluateDecision(definition, project(start), NOW)).isEqualTo(new ScheduleActivity(external, 1));
        var scheduled = event(ACTIVITY_SCHEDULED, "TIMER", 1);
        assertThat(engine.evaluateDecision(definition, project(start, scheduled), NOW)).isEqualTo(new Wait());
        var done = project(start, scheduled, event(ACTIVITY_COMPLETED, "TIMER", 1));
        var completion = (CompleteWorkflow) engine.evaluateDecision(definition, done, NOW);
        assertThat(completion.output()).containsEntry("TIMER", "{}");
    }

    @Test
    void stepsSharingAHandlerRetainIndependentRetriesAndResults() {
        var definition = new WorkflowDefinition(List.of(CUSTOMER, ORDERS));
        var failed = event(ACTIVITY_FAILED, CUSTOMER.stepId(), 1);
        failed.setRetryable(true);
        var state = project(failed);
        assertThat(state.getStatus()).isEqualTo("RUNNING");
        assertThat(engine.evaluateDecision(definition, state, NOW)).isEqualTo(new ScheduleActivity(CUSTOMER, 2));
        var customer = event(ACTIVITY_COMPLETED, CUSTOMER.stepId(), 2);
        customer.setPayload("1");
        assertThat(engine.evaluateDecision(definition, project(failed, customer), NOW))
                .isEqualTo(new ScheduleActivity(ORDERS, 1));
        var ordersFailed = event(ACTIVITY_FAILED, ORDERS.stepId(), 1);
        ordersFailed.setRetryable(true);
        assertThat(engine.evaluateDecision(definition, project(failed, customer, ordersFailed), NOW))
                .isEqualTo(new ScheduleActivity(ORDERS, 2));
        var orders = event(ACTIVITY_COMPLETED, ORDERS.stepId(), 2);
        orders.setPayload("2");
        var done = project(failed, customer, ordersFailed, orders);
        assertThat(done.getCompletedList()).containsExactlyInAnyOrder("fetchCustomer", "fetchOrders");
        assertThat(engine.evaluateDecision(definition, done, NOW))
                .isEqualTo(new CompleteWorkflow(Map.of("fetchCustomer", "1", "fetchOrders", "2")));
    }

    @Test
    void permanentFailureAndExhaustedRetriesFailWorkflow() {
        var definition = new WorkflowDefinition(List.of(CUSTOMER));
        var permanent = event(ACTIVITY_FAILED, CUSTOMER.stepId(), 1);
        permanent.setRetryable(false);
        assertThat(engine.evaluateDecision(definition, project(permanent), NOW)).isInstanceOf(FailWorkflow.class);
        var exhausted = event(ACTIVITY_FAILED, CUSTOMER.stepId(), 2);
        exhausted.setRetryable(true);
        assertThat(engine.evaluateDecision(definition, project(exhausted), NOW)).isInstanceOf(FailWorkflow.class);
    }

    @ParameterizedTest
    @EnumSource(value = EventType.class, names = {"WORKFLOW_COMPLETED", "WORKFLOW_FAILED"})
    void firstTerminalEventWinsEvenInHistoryWithLateCallbacks(EventType terminal) {
        var definition = new WorkflowDefinition(List.of(CUSTOMER));
        var state = project(event(terminal, null, null), event(ACTIVITY_COMPLETED, CUSTOMER.stepId(), 1),
                event(WORKFLOW_FAILED, null, null));
        assertThat(state.getStatus()).isEqualTo(terminal == WORKFLOW_FAILED ? "FAILED" : "COMPLETED");
        assertThat(state.getCompletedList()).isEmpty();
        assertThat(engine.evaluateDecision(definition, state, NOW)).isEqualTo(new Wait());
    }

    private WorkFlowState project(WorkFlowEvent... history) {
        for (int i = 0; i < history.length; i++) {
            history[i].setSequenceNumber(i + 1);
        }
        return events.project(List.of(history));
    }

    private WorkFlowEvent event(EventType type, String stepId, Integer attempt) {
        WorkFlowEvent event = new WorkFlowEvent();
        event.setWorkflowId("test");
        event.setEventType(type);
        event.setTimestamp(NOW);
        event.setStepId(stepId);
        event.setAttempt(attempt);
        return event;
    }
}
