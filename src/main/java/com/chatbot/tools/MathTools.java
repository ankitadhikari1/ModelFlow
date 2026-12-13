package com.chatbot.tools;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Locale;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/** Exact decimal arithmetic, so the model does not have to do sums in its head. */
final class MathTools {

	private static final int MAX_EXPRESSION_LENGTH = 500;
	private static final int MAX_EXPONENT = 9_999;
	private static final int MAX_DIGITS = 1_000;
	private static final MathContext CONTEXT = MathContext.DECIMAL128;

	@Tool(description = "Evaluate an arithmetic expression exactly with decimal numbers. Supports + - * / % ^, "
			+ "parentheses, unary minus and sqrt(x), abs(x), round(x, digits). Example: (1200 * 1.18 - 50) / 3. "
			+ "Division rounds to 34 significant digits.")
	public String calculate(@ToolParam(description = "Expression such as '(0.1 + 0.2) * 3' or 'sqrt(2) ^ 2'")
			String expression) {
		if (expression == null || expression.isBlank() || expression.length() > MAX_EXPRESSION_LENGTH) {
			return "ERROR: give an expression of 1 to " + MAX_EXPRESSION_LENGTH + " characters.";
		}
		try {
			BigDecimal value = new Parser(expression).parse();
			return value.stripTrailingZeros().toPlainString();
		} catch (ArithmeticException | IllegalArgumentException exception) {
			return "ERROR: " + exception.getMessage();
		}
	}

	/** Recursive descent: expression = term {(+|-) term}; term = unary {(*|/|%) unary}; unary = -unary | power. */
	private static final class Parser {
		private final String text;
		private int position;

		Parser(String text) {
			this.text = text;
		}

		BigDecimal parse() {
			BigDecimal value = expression();
			skipSpaces();
			if (position < text.length()) {
				throw new IllegalArgumentException("unexpected '" + text.charAt(position) + "' at position " + (position + 1) + ".");
			}
			return value;
		}

		private BigDecimal expression() {
			BigDecimal value = term();
			while (true) {
				if (accept('+')) {
					value = checked(value.add(term(), CONTEXT));
				} else if (accept('-')) {
					value = checked(value.subtract(term(), CONTEXT));
				} else {
					return value;
				}
			}
		}

		private BigDecimal term() {
			BigDecimal value = unary();
			while (true) {
				if (accept('*') || accept('×')) {
					value = checked(value.multiply(unary(), CONTEXT));
				} else if (accept('/') || accept('÷')) {
					value = value.divide(nonZero(unary()), CONTEXT);
				} else if (accept('%')) {
					value = value.remainder(nonZero(unary()), CONTEXT);
				} else {
					return value;
				}
			}
		}

		private BigDecimal power() {
			BigDecimal base = primary();
			if (!accept('^')) {
				return base;
			}
			BigDecimal exponent = unary(); // right-associative: 2^3^2 = 2^9, 2^-1 = 0.5
			int whole;
			try {
				whole = exponent.intValueExact();
			} catch (ArithmeticException exception) {
				throw new IllegalArgumentException("exponents must be whole numbers.");
			}
			if (Math.abs(whole) > MAX_EXPONENT) {
				throw new IllegalArgumentException("exponent is too large.");
			}
			if (whole < 0) {
				return BigDecimal.ONE.divide(nonZero(base).pow(-whole, CONTEXT), CONTEXT);
			}
			return checked(base.pow(whole, CONTEXT));
		}

		private BigDecimal unary() {
			if (accept('-')) {
				return unary().negate();
			}
			if (accept('+')) {
				return unary();
			}
			return power();
		}

		private BigDecimal primary() {
			skipSpaces();
			if (accept('(')) {
				BigDecimal value = expression();
				expect(')');
				return value;
			}
			if (position < text.length() && Character.isLetter(text.charAt(position))) {
				return function();
			}
			return number();
		}

		private BigDecimal function() {
			int start = position;
			while (position < text.length() && Character.isLetter(text.charAt(position))) {
				position++;
			}
			String name = text.substring(start, position).toLowerCase(Locale.ROOT);
			if (name.equals("pi")) {
				return new BigDecimal("3.141592653589793238462643383279503");
			}
			expect('(');
			BigDecimal argument = expression();
			BigDecimal result = switch (name) {
				case "sqrt" -> {
					if (argument.signum() < 0) {
						throw new IllegalArgumentException("square root of a negative number.");
					}
					yield argument.sqrt(CONTEXT);
				}
				case "abs" -> argument.abs();
				case "round" -> {
					int digits = 0;
					if (accept(',')) {
						digits = expression().intValue();
					}
					if (Math.abs(digits) > 100) {
						throw new IllegalArgumentException("round supports at most 100 digits.");
					}
					yield argument.setScale(digits, RoundingMode.HALF_UP);
				}
				default -> throw new IllegalArgumentException("unknown function '" + name + "'. Use sqrt, abs or round.");
			};
			expect(')');
			return result;
		}

		private BigDecimal number() {
			skipSpaces();
			int start = position;
			while (position < text.length()) {
				char c = text.charAt(position);
				boolean exponentSign = (c == '+' || c == '-') && position > start
						&& Character.toLowerCase(text.charAt(position - 1)) == 'e';
				if (Character.isDigit(c) || c == '.' || c == '_'
						|| ((c == 'e' || c == 'E') && position > start) || exponentSign) {
					position++;
				} else {
					break;
				}
			}
			if (start == position) {
				throw new IllegalArgumentException(position < text.length()
						? "expected a number at position " + (position + 1) + "."
						: "the expression ends too early.");
			}
			try {
				return checked(new BigDecimal(text.substring(start, position).replace("_", "")));
			} catch (NumberFormatException exception) {
				throw new IllegalArgumentException("invalid number '" + text.substring(start, position) + "'.");
			}
		}

		private static BigDecimal nonZero(BigDecimal value) {
			if (value.signum() == 0) {
				throw new ArithmeticException("division by zero.");
			}
			return value;
		}

		private static BigDecimal checked(BigDecimal value) {
			if (value.precision() - value.scale() > MAX_DIGITS || Math.abs((long) value.scale()) > MAX_DIGITS * 10L) {
				throw new IllegalArgumentException("the result is too large.");
			}
			return value;
		}

		private boolean accept(char expected) {
			skipSpaces();
			if (position < text.length() && text.charAt(position) == expected) {
				position++;
				return true;
			}
			return false;
		}

		private void expect(char expected) {
			if (!accept(expected)) {
				throw new IllegalArgumentException("expected '" + expected + "'.");
			}
		}

		private void skipSpaces() {
			while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
				position++;
			}
		}
	}
}
