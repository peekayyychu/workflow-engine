package com.engine.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.engine.activity.WorkStore;
import com.engine.exception.UnresolvedVariableException;
import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowEvent.EventType;
import com.engine.model.WorkFlowState;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.registry.WorkflowDefinitionRegistry;
import com.engine.repository.WorkFlowEventRepository;
import com.engine.resolver.VariableResolver;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class WorkflowCommands {
    private final JdbcTemplate jdbc;
    private final WorkflowDefinitionRegistry definitions;
    private final WorkFlowEventRepository events;
    private final WorkFlowEventService projection;
    private final WorkFlowDecisionEngine decisions;
    private final WorkStore work;
    private final VariableResolver resolver;
    private final ObjectMapper mapper;
    private final Clock clock;

    public WorkFlowEvent start(String workflowId, WorkflowDefinition definition, String input) {
        definitions.createInstance(workflowId, definition);
        var run = new Run(workflowId, definition, new ArrayList<>(), 0, now());
        WorkFlowEvent start = run.append(EventType.WORKFLOW_STARTED, null, null, input);
        advance(run);
        return start;
    }

    public void resume(String workflowId) {
        lockRunning(workflowId).ifPresent(this::advance);
    }

    record ActivityResult(String stepId, int attempt, StepType source, String leaseToken,
            boolean success, boolean retryable, String payload) {}

    public Optional<WorkFlowEvent> accept(String workflowId, ActivityResult result) {
        Optional<Run> pending = lockRunning(workflowId).filter(run -> run.expects(result));
        if (pending.isEmpty()) {
            return Optional.empty();
        }
        if (result.source == StepType.INTERNAL
                && !work.finish(workflowId, result.stepId, result.attempt, result.leaseToken)) {
            return Optional.empty();
        }
        Run run = pending.get();
        EventType type = result.success ? EventType.ACTIVITY_COMPLETED : EventType.ACTIVITY_FAILED;
        WorkFlowEvent event = run.append(type, result.stepId, result.attempt, result.payload);
        if (!result.success) {
            event.setRetryable(result.retryable);
        }
        advance(run);
        return Optional.of(event);
    }

    private record Instance(int version, String status, int definitionVersion, String definitionHash) {}

    private Optional<Run> lockRunning(String workflowId) {
        Instance instance = jdbc.query("""
                SELECT version, status, definition_version, definition_hash
                FROM workflow_instance WHERE workflow_id = ? FOR UPDATE
                """, (rs, row) -> new Instance(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4)), workflowId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow instance not found"));
        if (!"RUNNING".equals(instance.status)) {
            return Optional.empty();
        }

        List<WorkFlowEvent> history = events.findByWorkflowIdOrderBySequenceNumberAsc(workflowId);
        if (history.isEmpty() || history.size() != instance.version
                || history.getLast().getSequenceNumber() != instance.version) {
            throw new OptimisticLockingFailureException("History does not match instance version");
        }
        WorkflowDefinition definition = definitions.getForInstance(
                workflowId, instance.definitionVersion, instance.definitionHash);
        return Optional.of(new Run(workflowId, definition, new ArrayList<>(history), instance.version, now()));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private void advance(Run run) {
        while (true) {
            WorkFlowState state = projection.project(run.history);
            switch (decisions.evaluateDecision(run.definition, state, run.now)) {
                case WorkFlowDecision.Wait wait -> {
                    commitChanges(run, "RUNNING");
                    return;
                }
                case WorkFlowDecision.ScheduleActivity activity -> schedule(run, activity, state);
                case WorkFlowDecision.ScheduleTimer timer -> {
                    work.scheduleTimer(run.id, timer.stepId(), timer.deadline());
                    run.append(EventType.TIMER_STARTED, timer.stepId(), null, "{}").setDeadline(timer.deadline());
                }
                case WorkFlowDecision.FireTimer timer -> {
                    if (!work.fireTimer(run.id, timer.stepId(), run.now)) {
                        throw new OptimisticLockingFailureException("Timer no longer due");
                    }
                    run.append(EventType.TIMER_FIRED, timer.stepId(), null, "{}");
                }
                case WorkFlowDecision.CompleteWorkflow completed -> {
                    run.append(EventType.WORKFLOW_COMPLETED, null, null, mapper.writeValueAsString(completed.output()));
                    commitChanges(run, "COMPLETED");
                    return;
                }
                case WorkFlowDecision.FailWorkflow failed -> {
                    run.append(EventType.WORKFLOW_FAILED, null, null, failed.reason());
                    commitChanges(run, "FAILED");
                    return;
                }
            }
        }
    }

    private void schedule(Run run, WorkFlowDecision.ScheduleActivity activity, WorkFlowState state) {
        WorkflowStep step = activity.step();
        String json;
        try {
            json = mapper.writeValueAsString(resolver.resolve(step.defaultInput(), state, run.id, step.stepId()));
        } catch (UnresolvedVariableException invalid) {
            run.append(EventType.ACTIVITY_FAILED, step.stepId(), activity.attempt(), invalid.getMessage())
                    .setRetryable(false);
            return;
        }
        run.append(EventType.ACTIVITY_SCHEDULED, step.stepId(), activity.attempt(), json);
        if (step.type() == StepType.INTERNAL) {
            work.enqueue(run.id, step.stepId(), activity.attempt(), step.activityType(), json);
        }
    }

    private void commitChanges(Run run, String status) {
        int newVersion = run.history.size();
        if (newVersion == run.version) {
            return;
        }
        int updated = jdbc.update("""
                UPDATE workflow_instance SET version = ?, status = ?
                WHERE workflow_id = ? AND version = ? AND status = 'RUNNING'
                """, newVersion, status, run.id, run.version);
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Workflow version changed");
        }
        events.saveAll(run.history.subList(run.version, newVersion));
    }

    private record Run(String id, WorkflowDefinition definition, List<WorkFlowEvent> history, int version, Instant now) {
        boolean expects(ActivityResult result) {
            WorkFlowEvent last = history.getLast();
            return last.getEventType() == EventType.ACTIVITY_SCHEDULED
                    && last.getStepId().equals(result.stepId)
                    && last.getAttempt() == result.attempt
                    && definition.steps().stream().anyMatch(step ->
                            step.stepId().equals(result.stepId) && step.type() == result.source);
        }

        WorkFlowEvent append(EventType type, String stepId, Integer attempt, String payload) {
            WorkFlowEvent event = new WorkFlowEvent();
            event.setWorkflowId(id);
            event.setSequenceNumber(history.size() + 1);
            event.setEventType(type);
            event.setStepId(stepId);
            event.setAttempt(attempt);
            event.setPayload(payload);
            event.setTimestamp(now);
            history.add(event);
            return event;
        }
    }
}
