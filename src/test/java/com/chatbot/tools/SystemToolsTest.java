package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.chatbot.cli.ConsoleInput;

@EnabledOnOs({OS.MAC, OS.LINUX})
class SystemToolsTest {

	@Test
	void startsAndStopsOnlyManagedProcesses(@TempDir Path root) {
		var tool = new SystemTools(new PathGuard(root.toString()), new ActionConfirmer(new ConsoleInput()) {
			@Override
			public boolean confirm(String action) {
				return true;
			}
		});
		assertTrue(tool.stopProcess(ProcessHandle.current().pid()).startsWith("ERROR"));
		String result = tool.startProcess("sleep", List.of("30"), root.toString());
		assertTrue(result.startsWith("Started process "), result);
		long pid = Long.parseLong(result.substring("Started process ".length(), result.length() - 1));
		assertEquals("Stopped process " + pid + ".", tool.stopProcess(pid));
		assertTrue(tool.stopProcess(pid).startsWith("ERROR"));
	}

	@Test
	void openingLaunchableFilesRequiresApproval(@TempDir Path root) throws Exception {
		var asked = new java.util.ArrayList<String>();
		var tool = new SystemTools(new PathGuard(root.toString()), new ActionConfirmer(new ConsoleInput()) {
			@Override
			public boolean confirm(String action) {
				asked.add(action);
				return false;
			}
		});
		Path script = java.nio.file.Files.writeString(root.resolve("run.command"), "echo hi");
		Path executable = java.nio.file.Files.writeString(root.resolve("tool"), "#!/bin/sh\n");
		executable.toFile().setExecutable(true);
		Path document = java.nio.file.Files.writeString(root.resolve("notes.txt"), "hi");

		assertTrue(SystemTools.launchesCode(script));
		assertTrue(SystemTools.launchesCode(executable));
		assertTrue(SystemTools.launchesCode(root.resolve("Evil.app")));
		assertFalse(SystemTools.launchesCode(document));
		assertFalse(SystemTools.launchesCode(root));

		assertTrue(tool.openPath(script.toString()).startsWith("Cancelled"));
		assertEquals(1, asked.size());
		assertTrue(tool.runApplication("/tmp/evil").startsWith("ERROR"));
		assertTrue(tool.runApplication("-n").startsWith("ERROR"));
	}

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
