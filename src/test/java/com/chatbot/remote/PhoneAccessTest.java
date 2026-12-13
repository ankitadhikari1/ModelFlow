package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Runs PhoneAccess against a fake `tailscale` command that records how it was called. */
@DisabledOnOs(OS.WINDOWS)
class PhoneAccessTest {

	@TempDir
	Path directory;

	private Path fakeTailscale(String backendState) throws IOException {
		Path script = directory.resolve("tailscale");
		Files.writeString(script, """
				#!/bin/sh
				LOG="$(dirname "$0")/calls.log"; echo "$@" >> "$LOG"
				case "$1 $2" in
				  "status --json") echo '{"BackendState":"%s","Self":{"DNSName":"laptop.tail1234.ts.net."}}';;
				  "serve status") echo '{}';;
				  "serve http"*) printf 'Available within your tailnet:\\n\\nhttps://laptop.tail1234.ts.net/\\n|-- proxy http://127.0.0.1:8765\\n'
				    exec sleep 600;;
				esac
				""".formatted(backendState));
		script.toFile().setExecutable(true);
		return script;
	}

	/** Live processes started from this test's fake tailscale (the script execs into sleep while serving). */
	private long servingProcesses() {
		return ProcessHandle.current().descendants().filter(ProcessHandle::isAlive)
				.filter(process -> process.info().commandLine().orElse("").contains("sleep 600")).count();
	}

	private List<String> calls() throws IOException {
		Path log = directory.resolve("calls.log");
		return Files.exists(log) ? Files.readAllLines(log) : List.of();
	}

	@Test
	void sharesTheCompanionAndStopsSharing() throws Exception {
		PhoneAccess phone = new PhoneAccess(8765, fakeTailscale("Running").toString());
		List<String> progress = new ArrayList<>();
		assertEquals("https://laptop.tail1234.ts.net", phone.start(progress::add));
		assertEquals("https://laptop.tail1234.ts.net", phone.url().orElseThrow());
		assertEquals("https://laptop.tail1234.ts.net", phone.start(progress::add), "a second /phone reuses the share");
		assertTrue(calls().contains("serve http://127.0.0.1:8765"), calls().toString());

		assertTrue(servingProcesses() > 0, "tailscale serve should be running");
		assertTrue(phone.stop());
		assertTrue(phone.url().isEmpty());
		assertFalse(phone.stop(), "stopping twice is harmless");
		for (int i = 0; i < 50 && servingProcesses() > 0; i++) {
			Thread.sleep(100);
		}
		assertEquals(0, servingProcesses(), "the serve process stopped");
	}

	@Test
	void explainsWhatToFixWhenTailscaleIsNotReady() throws Exception {
		PhoneAccess notSignedIn = new PhoneAccess(8765, fakeTailscale("NeedsLogin").toString());
		IOException login = assertThrows(IOException.class, () -> notSignedIn.start(line -> {}));
		assertTrue(login.getMessage().contains("not signed in"), login.getMessage());

		PhoneAccess missing = new PhoneAccess(8765, directory.resolve("no-such-tailscale").toString());
		IOException absent = assertThrows(IOException.class, () -> missing.start(line -> {}));
		assertTrue(absent.getMessage().contains("not installed"), absent.getMessage());
	}
}
