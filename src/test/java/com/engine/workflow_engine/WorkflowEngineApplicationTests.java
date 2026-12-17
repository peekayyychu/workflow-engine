package com.engine.workflow_engine;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "workflow.polling.enabled=false")
class WorkflowEngineApplicationTests {

	@Test
	void contextLoads() {
	}

}
