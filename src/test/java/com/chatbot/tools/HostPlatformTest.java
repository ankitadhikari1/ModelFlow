package com.chatbot.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostPlatformTest {

	@Test
	void detectsEachOperatingSystem() {
		assertEquals(HostPlatform.Os.MAC, HostPlatform.detect("Mac OS X"));
		assertEquals(HostPlatform.Os.WINDOWS, HostPlatform.detect("Windows 11"));
		assertEquals(HostPlatform.Os.LINUX, HostPlatform.detect("Linux"));
		assertEquals(HostPlatform.Os.LINUX, HostPlatform.detect("FreeBSD"));
	}

	@Test
	void openAndShellCommandsNeverPassTargetsThroughAShellParser() {
		String tricky = "C:\\Users\\me\\a&calc.exe";
		try {
			List<String> open = HostPlatform.openCommand(tricky);
			assertEquals(tricky, open.getLast(), "target is one argument");
			assertFalse(open.contains("cmd") || open.contains("cmd.exe"), open.toString());
		} catch (java.io.IOException noOpener) {
			// A Linux system without xdg-open or gio gets a clear message instead.
			assertTrue(noOpener.getMessage().contains("xdg-utils"), noOpener.getMessage());
		}
		assertEquals("echo hi", HostPlatform.shell("echo hi").getLast());
	}

	@Test
	void freedesktopTrashKeepsRestoreInformation(@TempDir Path root) throws Exception {
		Path trash = root.resolve("Trash");
		Path first = Files.writeString(root.resolve("my notes.txt"), "one");
		Path moved = HostPlatform.moveToFreedesktopTrash(first, trash);
		assertEquals(trash.resolve("files/my notes.txt"), moved);
		String info = Files.readString(trash.resolve("info/my notes.txt.trashinfo"));
		assertTrue(info.startsWith("[Trash Info]\nPath="), info);
		assertTrue(info.contains("my%20notes.txt"), info);
		assertTrue(info.contains("DeletionDate="), info);

		Path second = Files.writeString(root.resolve("my notes.txt"), "two");
		assertEquals(trash.resolve("files/my notes 2.txt"), HostPlatform.moveToFreedesktopTrash(second, trash));
		assertTrue(Files.exists(trash.resolve("info/my notes 2.txt.trashinfo")));
	}

	@Test
	void trashFolderRenamesInsteadOfOverwriting(@TempDir Path root) throws Exception {
		Path trash = Files.createDirectories(root.resolve("bin"));
		Files.writeString(trash.resolve("a.txt"), "old");
		Path file = Files.writeString(root.resolve("a.txt"), "new");
		Path moved = HostPlatform.moveToFolder(file, trash);
		assertEquals(trash.resolve("a 2.txt"), moved);
		assertEquals("old", Files.readString(trash.resolve("a.txt")));
	}

	@Test
	void protectedFoldersMatchAnyLetterCase(@TempDir Path root) throws Exception {
		Files.createDirectories(root.resolve(".kube"));
		var guard = new PathGuard(root.toString());
		assertThrows(IllegalArgumentException.class, () -> guard.check(root.resolve(".SSH/id_rsa").toString()));
		assertThrows(IllegalArgumentException.class, () -> guard.check(root.resolve(".kube/config").toString()));
		assertTrue(PathGuard.isProtected(".Docker"));
		assertEquals(Path.of(System.getProperty("user.home"), "Desktop").toAbsolutePath(),
				new PathGuard(System.getProperty("user.home")).resolve("~\\Desktop"));
	}
}
