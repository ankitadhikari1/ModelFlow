package com.chatbot.tools;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Locale;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

final class MathTools {
	@Tool(description = "Calculate with two decimal numbers. Division rounds to 34 significant digits.")
	public String calculate(@ToolParam(description = "First decimal number") String left,
			@ToolParam(description = "add, subtract, multiply, or divide") String operation,
			@ToolParam(description = "Second decimal number") String right) {
		if (operation == null || left == null || right == null || left.length() > 100 || right.length() > 100) {
			return "ERROR: provide an operation and two decimal numbers of at most 100 characters.";
		}
		try {
			BigDecimal a = new BigDecimal(left.strip());
			BigDecimal b = new BigDecimal(right.strip());
			if (Math.abs((long) a.scale()) > 100 || Math.abs((long) b.scale()) > 100) {
				return "ERROR: decimal scale exceeds 100.";
			}
			return switch (operation.strip().toLowerCase(Locale.ROOT)) {
				case "add", "+" -> a.add(b).stripTrailingZeros().toPlainString();
				case "subtract", "-" -> a.subtract(b).stripTrailingZeros().toPlainString();
				case "multiply", "*" -> a.multiply(b).stripTrailingZeros().toPlainString();
				case "divide", "/" -> b.signum() == 0 ? "ERROR: division by zero."
						: a.divide(b, MathContext.DECIMAL128).stripTrailingZeros().toPlainString();
				default -> "ERROR: choose add, subtract, multiply, or divide.";
			};
		} catch (NumberFormatException exception) {
			return "ERROR: invalid decimal number.";
		}
	}
}
