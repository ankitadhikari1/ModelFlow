package com.chatbot.service;

/** The model's tool request and the result reported back to it. */
public record ToolActivity(int id, String name, String arguments, Status status, String result) {

	public enum Status {
		REQUESTED, RETURNED, FAILED, STOPPED
	}

	ToolActivity finish(Status status, String result) {
		return new ToolActivity(id, name, arguments, status, result);
	}
}
