package com.engine.service;

import static com.engine.model.WorkFlowEvent.EventType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;

import com.engine.activity.WorkStore;
import com.engine.model.StepType;
import com.engine.model.WorkFlowEvent;
import com.engine.model.WorkflowDefinition;
import com.engine.model.WorkflowStep;
import com.engine.model.request.WorkFlowStartRequest;
import com.engine.registry.WorkflowDefinitionRegistry;
import com.engine.repository.WorkflowSummaryRepository;

@SpringBootTest(properties = {
        "workflow.polling.enabled=false",
        "workflow.api.username=workflow",
        "workflow.api.password=test-api-password",
        "workflow.http.allowed-urls=http://127.0.0.1:9191/test"
})
@AutoConfigureMockMvc
class WorkflowCommandTests {
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final WorkflowStep EXTERNAL = new WorkflowStep("review", StepType.EXTERNAL, null, null, 1);
    private static final WorkflowStep TIMER =
            new WorkflowStep("pause", StepType.TIMER, null, Map.of("durationSeconds", 5), 0);

    @Autowired MockMvc mvc;
    @Autowired WorkFlowOrchestrator orchestrator;
    @Autowired WorkFlowEventService events;
    @Autowired WorkflowDefinitionRegistry definitions;
    @Autowired WorkflowSummaryRepository summaries;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @MockitoBean Clock clock;
    @Autowired WorkStore work;
    @MockitoSpyBean WorkFlowDecisionEngine decisions;

    private final String id = "test-" + UUID.randomUUID();
    private final String cacheKey = "wf:instance:" + id + ":1";

    @BeforeEach
    void setTime() {
        when(clock.instant()).thenReturn(NOW);
    }

    @AfterEach
    void cleanUp() {
        for (String table : List.of("activity_task", "workflow_timer", "workflow_event",
                "workflow_definition", "workflow_instance")) {
            jdbc.update("DELETE FROM " + table + " WHERE workflow_id = ?", id);
        }
        redis.delete(List.of(cacheKey, "wf:template:" + id));
    }

    @Test
    void dashboardTracksTheCurrentAttemptAndTerminalStatusWithoutPayloads() throws Exception {
        var headers = new HttpHeaders();
        headers.setBasicAuth("workflow", "test-api-password");
        var list = get("/api/v1/workflows").headers(headers);
        start(EXTERNAL);
        orchestrator.callback(id, "review", 1, false, "private");
        mvc.perform(list).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].workflowId").value(id))
                .andExpect(jsonPath("$[0].status").value("RUNNING"))
                .andExpect(jsonPath("$[0].totalEvents").value(4))
                .andExpect(jsonPath("$[0].stepType").value("EXTERNAL"))
                .andExpect(jsonPath("$[0].payload").doesNotExist())
                .andExpect(jsonPath("$[0].events").doesNotExist());
        orchestrator.callback(id, "review", 2, true, "{}");
        mvc.perform(list).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$[0].totalEvents").value(6))
                .andExpect(jsonPath("$[0].stepType").doesNotExist());
    }

    @Test
    void rejectInvalidStartsBeforeWritingAndProtectLegacyIds() throws Exception {
        mvc.perform(request("/start")).andExpect(status().isBadRequest());
        mvc.perform(request("/start").content("""
                {"definition":{"steps":[{"stepId":"call","type":"INTERNAL","activityType":"UNKNOWN","retryCount":0}]}}
                """)).andExpect(status().isBadRequest());
        mvc.perform(request("/resume")).andExpect(status().isNotFound());
        assertThat(history()).isEmpty();
        assertThat(rows("workflow_definition")).isZero();
        assertThat(rows("workflow_instance")).isZero();

        jdbc.update("""
                INSERT INTO workflow_event (workflow_id, sequence_number, event_type, timestamp)
                VALUES (?, 1, 'WORKFLOW_STARTED', now())
                """, id);
        assertThatThrownBy(() -> start(EXTERNAL)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("409");
        assertThat(summaries.recent()).extracting(WorkflowSummaryRepository.Summary::workflowId)
                .doesNotContain(id);
        assertThat(history()).hasSize(1);
    }

    @Test
    void cacheLossOrReplacementCannotChangeRunningDefinition() throws Exception {
        mvc.perform(request("/start").content("""
                {"initialInput":{"n":3},"definition":{"steps":[{"stepId":"review","type":"EXTERNAL"}]}}
                """)).andExpect(status().isOk());
        assertThat(history().getFirst().getPayload()).isEqualTo("{\"n\":3}");
        assertThat(rows("activity_task")).isZero();
        assertThatThrownBy(() -> start(TIMER)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("409");
        String original = redis.opsForValue().get(cacheKey);
        assertThat(original).isNotNull();
        redis.delete(cacheKey);
        mvc.perform(request("/resume")).andExpect(status().isOk());
        assertThat(redis.opsForValue().get(cacheKey)).isEqualTo(original);
        definitions.registerTemplate(id, new WorkflowDefinition(List.of(TIMER)));
        redis.opsForValue().set(cacheKey, redis.opsForValue().get("wf:template:" + id));

        mvc.perform(request("/activity/review/complete")).andExpect(status().isBadRequest());
        mvc.perform(request("/activity/other/complete?attempt=1")).andExpect(status().isConflict());
        mvc.perform(request("/activity/review/complete?attempt=1")).andExpect(status().isOk());
        assertThat(redis.opsForValue().get(cacheKey)).isEqualTo(original);
        mvc.perform(request("/activity/review/complete?attempt=1")).andExpect(status().isConflict());
        mvc.perform(request("/resume")).andExpect(status().isOk());
        assertThat(history()).extracting(WorkFlowEvent::getEventType).containsExactly(
                WORKFLOW_STARTED, ACTIVITY_SCHEDULED, ACTIVITY_COMPLETED, WORKFLOW_COMPLETED);
        assertThat(history().get(2).getPayload()).isEqualTo("{}");
    }

    @Test
    void retryOnlyAcceptsCurrentAttemptAndFailedHistoryIsFinal() throws Exception {
        start(EXTERNAL);
        assertThat(orchestrator.workerResult(id, "review", 1, "bad", true, false, "{}")).isFalse();
        mvc.perform(request("/activity/review/fail?attempt=1").content("{}")).andExpect(status().isOk());
        assertThat(events.getWorkFlowState(id).getStatus()).isEqualTo("RUNNING");
        assertThat(history().getLast().getAttempt()).isEqualTo(2);
        mvc.perform(request("/activity/review/complete?attempt=1")).andExpect(status().isConflict());
        mvc.perform(request("/activity/review/fail?attempt=2").content("{}")).andExpect(status().isOk());
        mvc.perform(request("/activity/review/complete?attempt=2")).andExpect(status().isConflict());
        orchestrator.processWorkFlow(id);
        orchestrator.processWorkFlow(id);
        assertThat(history()).extracting(WorkFlowEvent::getEventType).containsExactly(
                WORKFLOW_STARTED, ACTIVITY_SCHEDULED, ACTIVITY_FAILED, ACTIVITY_SCHEDULED,
                ACTIVITY_FAILED, WORKFLOW_FAILED);
    }

    @Test
    void permanentResolutionFailureDoesNotScheduleRetries() {
        start(EXTERNAL, new WorkflowStep("next", StepType.EXTERNAL, null, Map.of("x", "${review.absent}"), 3));
        orchestrator.callback(id, "review", 1, true, "{}");
        assertThat(history()).extracting(WorkFlowEvent::getEventType).containsExactly(
                WORKFLOW_STARTED, ACTIVITY_SCHEDULED, ACTIVITY_COMPLETED, ACTIVITY_FAILED, WORKFLOW_FAILED);
        assertThat(history().get(3).getRetryable()).isFalse();
    }

    @Test
    void concurrentResumesFireOneTimerAndEnqueueOneInternalTask() throws Exception {
        start(TIMER, new WorkflowStep("send", StepType.INTERNAL, "HTTP_CALL",
                Map.of("url", "http://127.0.0.1:9191/test"), 0));
        assertThat(summaries.recent().getFirst().stepType()).isEqualTo("TIMER");
        when(clock.instant()).thenReturn(NOW.plusSeconds(4));
        orchestrator.processWorkFlow(id);
        assertThat(history()).hasSize(2);
        assertThat(history().getLast().getDeadline()).isEqualTo(NOW.plusSeconds(5));

        when(clock.instant()).thenReturn(NOW.plusSeconds(6));
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var resumes = pool.invokeAll(java.util.Collections.nCopies(2, () -> {
                barrier.await(5, TimeUnit.SECONDS);
                orchestrator.processWorkFlow(id);
                return null;
            }), 15, TimeUnit.SECONDS);
            for (var resume : resumes) {
                resume.get();
            }
        }
        assertThat(rows("activity_task")).isOne();
        assertThat(summaries.recent().getFirst().stepType()).isEqualTo("INTERNAL");
        assertThat(work.dueTimers(NOW.plusSeconds(10))).doesNotContain(id);
        mvc.perform(request("/activity/send/complete?attempt=1")).andExpect(status().isConflict());
        assertThat(orchestrator.workerResult(id, "send", 1, "stale", true, false, "{}")).isFalse();
        assertThat(history()).extracting(WorkFlowEvent::getEventType).containsExactly(
                WORKFLOW_STARTED, TIMER_STARTED, TIMER_FIRED, ACTIVITY_SCHEDULED);
        assertThat(jdbc.queryForObject("SELECT version FROM workflow_instance WHERE workflow_id = ?",
                Integer.class, id)).isEqualTo(4);
    }

    @Test
    void failedCommandRollsBackDefinitionAndRetryStartsANewTransaction() {
        // First evaluation schedules a timer. Abort before committing the new history.
        doCallRealMethod().doThrow(new IllegalStateException("simulated write failure"))
                .doThrow(new OptimisticLockingFailureException("simulated conflict"))
                .doCallRealMethod().when(decisions).evaluateDecision(any(), any(), any());
        assertThatThrownBy(() -> start(TIMER)).hasMessageContaining("simulated write failure");
        assertThat(history()).isEmpty();
        assertThat(rows("workflow_instance")).isZero();
        assertThat(rows("workflow_definition")).isZero();
        assertThat(rows("workflow_timer")).isZero();
        assertThat(redis.hasKey(cacheKey)).isFalse();
        start(TIMER);
        assertThat(history()).hasSize(2);
        assertThat(rows("workflow_timer")).isOne();
    }

    private MockHttpServletRequestBuilder request(String path) {
        var headers = new HttpHeaders();
        headers.setBasicAuth("workflow", "test-api-password");
        return post("/api/v1/workflows/" + id + path).headers(headers).contentType(MediaType.APPLICATION_JSON);
    }

    private void start(WorkflowStep... steps) {
        orchestrator.start(id, new WorkFlowStartRequest(new WorkflowDefinition(List.of(steps)), null, null));
    }

    private List<WorkFlowEvent> history() {
        return events.getEventsByWorkflowId(id);
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE workflow_id = ?", Integer.class, id);
    }
}
