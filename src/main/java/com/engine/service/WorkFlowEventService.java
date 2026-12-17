package com.engine.service;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkFlowState;
import com.engine.repository.WorkFlowEventRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class WorkFlowEventService {
    private final WorkFlowEventRepository workFlowEventRepository;

    @Transactional(readOnly = true)
    public List<WorkFlowEvent> getEventsByWorkflowId(String workflowId) {
        return workFlowEventRepository.findByWorkflowIdOrderBySequenceNumberAsc(workflowId);
    }

    @Transactional(readOnly = true)
    public WorkFlowState getWorkFlowState(String workflowId) {
        List<WorkFlowEvent> events = getEventsByWorkflowId(workflowId);
        if (events.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workflow " + workflowId + " not found");
        }
        return project(events);
    }

    public WorkFlowState project(List<WorkFlowEvent> events) {
        WorkFlowState state = new WorkFlowState();
        state.setEvents(List.copyOf(events));
        state.setWorkflowId(events.getFirst().getWorkflowId());
        state.setTotalEvents(events.size());
        state.setCurrentSequenceNumber(events.getLast().getSequenceNumber());
        state.setLastUpdated(events.getLast().getTimestamp());
        state.setStatus("RUNNING");

        for (WorkFlowEvent event : events) {
            switch (event.getEventType()) {
                case WORKFLOW_COMPLETED -> {
                    state.setStatus("COMPLETED");
                    return state;
                }
                case WORKFLOW_FAILED -> {
                    state.setStatus("FAILED");
                    return state;
                }
                case ACTIVITY_COMPLETED -> state.getCompletedList().add(event.getStepId());
                case TIMER_STARTED -> state.getPendingTimers().add(event.getStepId());
                case TIMER_FIRED -> {
                    state.getPendingTimers().remove(event.getStepId());
                    state.getCompletedList().add(event.getStepId());
                }
                case WORKFLOW_STARTED, ACTIVITY_SCHEDULED, ACTIVITY_FAILED -> {}
            }
        }
        return state;
    }
}
