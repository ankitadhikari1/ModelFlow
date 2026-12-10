package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs({OS.MAC, OS.LINUX})
class MavenVerificationTest {

	@TempDir
	Path project;

	@Test
	void rerunKeepsTheFailedResultAndMarksItStaleAfterTheFix() throws Exception {
		Files.writeString(project.resolve("pom.xml"), "<project/>");
		Path source = Files.createDirectory(project.resolve("src")).resolve("answer");
		Files.writeString(source, "wrong\n");
		Path wrapper = Files.writeString(project.resolve("mvnw"), """
				#!/bin/sh
				if [ "$(cat src/answer)" = "correct" ]; then
				  echo '[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 1'
				  exit 0
				fi
				awk 'BEGIN { for (i = 0; i < 25000; i++) printf "x"; print "" }'
				echo '[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 1'
				exit 1
				""");
		Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
		MavenVerification verification = new MavenVerification(project.toString(), new PathGuard(project.toString()));
		try {
			verification.start();
			var first = waitForResult(verification);
			assertEquals(MavenVerification.Status.FAILED, first.run().status());
			assertEquals(MavenVerification.Freshness.CURRENT, first.freshness());
			assertEquals(1, first.run().totals().failures());
			assertTrue(first.run().output().contains("[truncated"));

			Files.writeString(source, "correct\n");
			assertEquals(MavenVerification.Freshness.STALE, verification.report().results().getFirst().freshness());
			verification.start();
			var second = waitForResult(verification);
			assertEquals(MavenVerification.Status.PASSED, second.run().status());
			assertEquals(MavenVerification.Freshness.CURRENT, second.freshness());
			assertEquals(1, second.run().totals().skipped());
			assertEquals(first.run().id(), verification.report().results().getLast().run().id());
		} finally {
			verification.stop();
		}
	}

	private static MavenVerification.Result waitForResult(MavenVerification verification) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
		while (System.nanoTime() < deadline) {
			var latest = verification.report().results().getFirst();
			if (latest.run().status() != MavenVerification.Status.RUNNING) return latest;
			Thread.sleep(20);
		}
		throw new AssertionError("Timed out waiting for Maven verification");
	}
}
