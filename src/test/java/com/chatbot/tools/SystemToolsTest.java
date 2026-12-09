package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

@EnabledOnOs({OS.MAC, OS.LINUX})
class SystemToolsTest {

	@Test
	void drainsAllOutputAndRetainsOnlyTheBoundedPrefix() throws Exception {
		SystemTools.Exec result = SystemTools.run(
				List.of("/bin/sh", "-c", "awk 'BEGIN {for (i=0; i<100000; i++) printf \"x\"}'"),
				null, Duration.ofSeconds(5));

		assertFalse(result.timedOut());
		assertEquals(0, result.exitCode());
		assertEquals("x".repeat(4_000) + "\n...[truncated, 96000 more characters]", result.output());
	}

	@Test
	void timeoutRetainsOutputFromBeforeTheProcessTreeWasStopped() throws Exception {
		SystemTools.Exec result = SystemTools.run(List.of("/bin/sh", "-c", "printf started; sleep 15 & wait"),
				null, Duration.ofSeconds(1));

		assertTrue(result.timedOut());
		assertEquals(-1, result.exitCode());
		assertEquals("started", result.output());
	}
}
