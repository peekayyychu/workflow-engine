package com.engine.controller;

import java.util.List;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.engine.repository.WorkflowSummaryRepository;
import com.engine.repository.WorkflowSummaryRepository.Summary;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class DashboardController {
    private final WorkflowSummaryRepository summaries;

    @GetMapping("/workflows")
    public List<Summary> recentWorkflows() {
        return summaries.recent();
    }

    @GetMapping("/csrf")
    public CsrfToken csrf(CsrfToken token) {
        return token;
    }
}
