package com.chatbot.cli;

import java.util.Map;
import java.util.TreeMap;

import com.chatbot.service.ToolActivity.Status;

/** One disclosure per turn. The editor lock guards these display-only entries. */
final class TerminalToolCalls {
	private record Call(String name, Status status) {}
	private final Map<Integer, Call> calls = new TreeMap<>();

	void update(int id, String name, Status status) {
		calls.put(id, new Call(name, status));
	}

	String label() {
		long running = calls.values().stream().filter(call -> call.status() == Status.REQUESTED).count();
		return countLabel(calls.size()) + (running == 0 ? "" : " · " + running + " running");
	}

	static String countLabel(int count) {
		return count + (count == 1 ? " tool call" : " tool calls");
	}

	java.util.List<String> details() {
		return calls.values().stream().map(call -> "        " + call.name() + " · " + switch (call.status()) {
			case REQUESTED -> "Running";
			case RETURNED -> "Done";
			case FAILED -> "Failed";
			case STOPPED -> "Stopped";
		}).toList();
	}
}
