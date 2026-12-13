package com.chatbot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.chatbot.tools.ToolCatalog;

@SpringBootTest(properties = {
		"chatbot.cli.enabled=false",
		"chatbot.warmup.enabled=false",
		"spring.ai.openai.api-key=test-key"
})
class DecisionDrivenChatbotApplicationTests {

	@Test
	void newToolsAreRegistered(@Autowired ToolCatalog catalog) {
		for (String name : List.of("fetchWebPage", "gitInfo", "openUrl", "deletePath", "startProcess", "stopProcess",
				"sendRequest", "downloadFile", "promptUser", "confirmWithUser", "sendNotification",
				"copyToClipboard", "pasteFromClipboard", "scheduleTask")) {
			assertNotNull(catalog.find(name, false), name);
		}
		for (String removed : List.of("replaceFile", "permanentlyDeleteFile", "deleteFile", "deleteFolder")) {
			assertNull(catalog.find(removed, false), removed);
		}
		var prompt = catalog.find("promptUser", false).callback();
		assertTrue(prompt.getToolMetadata().returnDirect());
		assertEquals("Which file should I open?", prompt.call("{\"question\":\"Which file should I open?\"}"));
	}

}
