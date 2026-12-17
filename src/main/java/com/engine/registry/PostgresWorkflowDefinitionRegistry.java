package com.engine.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import com.engine.model.WorkflowDefinition;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
@Slf4j
public class PostgresWorkflowDefinitionRegistry implements WorkflowDefinitionRegistry {
    private static final String TEMPLATE_PREFIX = "wf:template:";
    private static final int INITIAL_VERSION = 1;

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Override
    public void registerTemplate(String definitionKey, WorkflowDefinition definition) {
        redis.opsForValue().set(TEMPLATE_PREFIX + definitionKey, mapper.writeValueAsString(definition));
    }

    @Override
    public WorkflowDefinition getTemplate(String definitionKey) {
        String json = redis.opsForValue().get(TEMPLATE_PREFIX + definitionKey);
        return json == null ? null : mapper.readValue(json, WorkflowDefinition.class);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void createInstance(String workflowId, WorkflowDefinition definition) {
        String json = mapper.writeValueAsString(definition);
        int inserted = jdbc.update("""
                INSERT INTO workflow_instance (workflow_id, version, status, definition_version, definition_hash)
                SELECT ?, 0, 'RUNNING', ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM workflow_event WHERE workflow_id = ?)
                ON CONFLICT (workflow_id) DO NOTHING
                """, workflowId, INITIAL_VERSION, hash(json), workflowId);
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Workflow ID already used");
        }
        jdbc.update("INSERT INTO workflow_definition (workflow_id, version, snapshot) VALUES (?, ?, ?)",
                workflowId, INITIAL_VERSION, json);
        cacheAfterCommit(key(workflowId, INITIAL_VERSION), json);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public WorkflowDefinition getForInstance(String workflowId, int version, String expectedHash) {
        String key = key(workflowId, version);
        String json = null;
        try {
            json = redis.opsForValue().get(key);
        } catch (RuntimeException unavailable) {
            log.warn("Cannot read definition cache for {}", workflowId, unavailable);
        }
        if (json == null || !hash(json).equals(expectedHash)) {
            json = jdbc.queryForObject("""
                    SELECT snapshot FROM workflow_definition WHERE workflow_id = ? AND version = ?
                    """, String.class, workflowId, version);
            if (json == null || !hash(json).equals(expectedHash)) {
                throw new IllegalStateException("Invalid definition snapshot for " + workflowId);
            }
            cacheAfterCommit(key, json);
        }
        return mapper.readValue(json, WorkflowDefinition.class);
    }

    private void cacheAfterCommit(String key, String json) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    redis.opsForValue().set(key, json, Duration.ofHours(1));
                } catch (RuntimeException unavailable) {
                    log.warn("Cannot cache definition for {}", key, unavailable);
                }
            }
        });
    }

    private static String key(String workflowId, int version) {
        return "wf:instance:" + workflowId + ":" + version;
    }

    private static String hash(String snapshot) {
        try {
            byte[] bytes = snapshot.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
