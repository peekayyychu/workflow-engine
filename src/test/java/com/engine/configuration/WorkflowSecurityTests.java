package com.engine.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "workflow.polling.enabled=false",
        "workflow.api.username=workflow",
        "workflow.api.password=test-only"
})
@AutoConfigureMockMvc
class WorkflowSecurityTests {
    @Autowired MockMvc mvc;

    @Test
    void workflowAndMonitoringEndpointsRequireCredentials() throws Exception {
        mvc.perform(post("/api/v1/workflows/test/resume")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics").headers(basic("wrong"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/metrics").headers(basic("test-only"))).andExpect(status().isOk());
        mvc.perform(get("/actuator/env").headers(basic("test-only"))).andExpect(status().isNotFound());
    }

    @Test
    void acceptsStatelessApiPostsButRejectsCrossOriginBrowserPosts() throws Exception {
        var auth = basic("test-only");
        mvc.perform(post("/api/v1/workflows/test/start").headers(auth)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/workflows/test/start").headers(auth).header("Origin", "https://example.org"))
                .andExpect(status().isForbidden());
    }

    private HttpHeaders basic(String password) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth("workflow", password);
        return headers;
    }
}
