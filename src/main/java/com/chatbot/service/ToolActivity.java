package com.chatbot.service;

/** The model's tool request and the result reported back to it. */
public record ToolActivity(int id, String name, String arguments, Status status, String result) {

	public enum Status {
		REQUESTED, RETURNED, FAILED, STOPPED
	}

	static Status resultStatus(String data) {
		String text = data == null ? "" : data.stripLeading();
		if (text.startsWith("\"")) text = text.substring(1);
		if (text.startsWith("Cancelled by the user")) return Status.STOPPED;
		if (text.startsWith("ERROR:") || text.startsWith("Invalid arguments for ")
				|| text.startsWith("Tool unavailable") || text.startsWith("The MCP call failed")) return Status.FAILED;
		return Status.RETURNED;
	}

	ToolActivity finish(Status status, String result) {
		return new ToolActivity(id, name, arguments, status, result);
	}
}
