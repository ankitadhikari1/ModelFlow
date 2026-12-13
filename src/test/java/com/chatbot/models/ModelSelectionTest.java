package com.chatbot.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.env.MockEnvironment;

import com.chatbot.router.ModelType;

class ModelSelectionTest {

	@TempDir
	Path directory;

	@Test
	void parsesProviderPrefixesAndGuessesBareNames() {
		assertEquals(new ModelChoice(Provider.OLLAMA, "qwen3.5:4b"), ModelChoice.parse("ollama:qwen3.5:4b", null));
		assertEquals(new ModelChoice(Provider.ANTHROPIC, "claude-sonnet-5-5"), ModelChoice.parse("claude-sonnet-5-5", null));
		assertEquals(new ModelChoice(Provider.OPENAI, "o4-mini"), ModelChoice.parse("o4-mini", null));
		assertEquals(new ModelChoice(Provider.OLLAMA, "llama3.2:3b"), ModelChoice.parse("llama3.2:3b", Provider.OLLAMA));
		assertEquals(new ModelChoice(Provider.ANTHROPIC, "x"), ModelChoice.parse("claude:x", null));
		assertNull(ModelChoice.parse("mystery-model", null));
		assertNull(ModelChoice.parse("  ", Provider.OPENAI));
		assertEquals("anthropic:claude-haiku-5-5", new ModelChoice(Provider.ANTHROPIC, "claude-haiku-5-5").id());
	}

	@Test
	void keepsEarlierOpenAiDefaultsWhenOnlyOpenAiIsConfigured() {
		ModelSelection selection = selection(new MockEnvironment().withProperty("spring.ai.openai.api-key", "sk-test")
				.withProperty("spring.ai.anthropic.api-key", Provider.MISSING_KEY)
				.withProperty("spring.ai.openai.chat.options.model", "gpt-4.1")
				.withProperty("agent.cloud.fast-model", "gpt-4.1-mini")
				.withProperty("spring.ai.ollama.chat.options.model", "qwen3.5:4b"));
		assertEquals("openai:gpt-4.1", selection.get(ModelType.CLOUD_STRONG).id());
		assertEquals("openai:gpt-4.1-mini", selection.get(ModelType.CLOUD_FAST).id());
		assertEquals("ollama:qwen3.5:4b", selection.get(ModelType.LOCAL).id());
		assertTrue(selection.hasKey(Provider.OPENAI));
		assertFalse(selection.hasKey(Provider.ANTHROPIC));
	}

	@Test
	void defaultsToClaudeWhenOnlyAnthropicHasAKey() {
		ModelSelection selection = selection(new MockEnvironment()
				.withProperty("spring.ai.openai.api-key", Provider.MISSING_KEY)
				.withProperty("spring.ai.anthropic.api-key", "sk-ant-test"));
		assertEquals(Provider.ANTHROPIC, selection.get(ModelType.CLOUD_STRONG).provider());
		assertEquals(Provider.ANTHROPIC, selection.get(ModelType.CLOUD_FAST).provider());
	}

	@Test
	void savedChoicesWinAndChangesAreWrittenWithoutTouchingOtherSettings() throws Exception {
		Path env = Files.writeString(directory.resolve(".env"),
				"# my settings\nOPENAI_API_KEY=sk-keep\nMODELFLOW_FAST_MODEL=openai:gpt-4.1-mini\n");
		ModelSelection selection = new ModelSelection(new MockEnvironment()
				.withProperty("spring.ai.openai.api-key", "sk-keep")
				.withProperty("spring.ai.anthropic.api-key", "sk-ant")
				.withProperty("agent.models.fast", "openai:gpt-4.1-mini")
				.withProperty("agent.models.strong", "anthropic:claude-opus-5-5")
				.withProperty("agent.models.local", "llama3.2:3b"), new SettingsFile(env));
		assertEquals("anthropic:claude-opus-5-5", selection.get(ModelType.CLOUD_STRONG).id());
		assertEquals("ollama:llama3.2:3b", selection.get(ModelType.LOCAL).id());

		selection.set(ModelType.CLOUD_FAST, new ModelChoice(Provider.ANTHROPIC, "claude-haiku-5-5"));
		selection.set(ModelType.LOCAL, new ModelChoice(Provider.OLLAMA, "gemma3:4b"));
		assertEquals("anthropic:claude-haiku-5-5", selection.get(ModelType.CLOUD_FAST).id());
		String saved = Files.readString(env);
		assertTrue(saved.startsWith("# my settings\nOPENAI_API_KEY=sk-keep\n"), saved);
		assertTrue(saved.contains("MODELFLOW_FAST_MODEL=anthropic:claude-haiku-5-5"), saved);
		assertFalse(saved.contains("gpt-4.1-mini"), saved);
		assertTrue(saved.contains("MODELFLOW_LOCAL_MODEL=ollama:gemma3:4b"), saved);
		assertTrue(saved.contains("MODELFLOW_LOCAL_ENABLED=true"), saved);
		if (!System.getProperty("os.name").startsWith("Windows")) {
			assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
					Files.getPosixFilePermissions(env)));
		}
	}

	@Test
	void slotsOnlyAcceptMatchingProviders() {
		ModelSelection selection = selection(new MockEnvironment());
		assertThrows(IllegalArgumentException.class,
				() -> selection.set(ModelType.LOCAL, new ModelChoice(Provider.OPENAI, "gpt-4.1")));
		assertThrows(IllegalArgumentException.class,
				() -> selection.set(ModelType.CLOUD_STRONG, new ModelChoice(Provider.OLLAMA, "llama3.2")));
	}

	@Test
	void reasoningModelsGetNoTemperature() {
		assertNull(ModelClients.openAiOptions("o4-mini").build().getTemperature());
		assertNull(ModelClients.openAiOptions("gpt-5.2").build().getTemperature());
		assertEquals(0.7, ModelClients.openAiOptions("gpt-4.1").build().getTemperature());
		assertEquals("llama3.2:3b", ModelClients.localOptions("llama3.2:3b", false).build().getModel());
	}

	@Test
	void missingKeyGivesAnActionableError() {
		ModelSelection selection = selection(new MockEnvironment()
				.withProperty("spring.ai.openai.api-key", "sk-test")
				.withProperty("agent.models.strong", "anthropic:claude-opus-5-5"));
		ModelClients clients = new ModelClients(selection, null, null, null, false);
		IllegalStateException error = assertThrows(IllegalStateException.class, () -> clients.client(ModelType.CLOUD_STRONG));
		assertTrue(error.getMessage().contains("modelflow config set ANTHROPIC_API_KEY"), error.getMessage());
	}

	private ModelSelection selection(MockEnvironment environment) {
		return new ModelSelection(environment, new SettingsFile(directory.resolve(".env")));
	}

	/** The app must start with only an Anthropic key, and route cloud slots to Claude. */
	@SpringBootTest(properties = {
			"chatbot.cli.enabled=false",
			"chatbot.warmup.enabled=false",
			"spring.ai.openai.api-key=not-set",
			"spring.ai.anthropic.api-key=sk-ant-test",
			"agent.models.fast=", "agent.models.strong="
	})
	@org.junit.jupiter.api.Nested
	class AnthropicOnly {

		@Test
		void startsAndBuildsClaudeClients(@Autowired ModelSelection selection, @Autowired ModelClients clients) {
			assertEquals(Provider.ANTHROPIC, selection.get(ModelType.CLOUD_STRONG).provider());
			ChatClient client = clients.client(ModelType.CLOUD_STRONG);
			assertTrue(client != null);
			assertFalse(selection.hasKey(Provider.OPENAI));
		}
	}
}
