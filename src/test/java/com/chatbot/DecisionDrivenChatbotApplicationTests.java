package com.chatbot;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
		"chatbot.cli.enabled=false",
		"chatbot.warmup.enabled=false",
		"spring.ai.openai.api-key=test-key"
})
class DecisionDrivenChatbotApplicationTests {

	@Test
	void contextLoads() {
	}

}
