package com.chatbot.tools;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class DateTimeTools {

	private static final DateTimeFormatter FORMAT =
			DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss zzz (EEEE)", Locale.ENGLISH);

	@Tool(description = "Get the current date, time, weekday and time zone. Use it for questions about today, "
			+ "now, the current time, or relative dates like 'tomorrow' or 'next Friday'.")
	public String getCurrentDateTime(
			@ToolParam(description = "IANA time zone such as 'Asia/Kolkata' or 'America/New_York'. "
					+ "Leave empty for this computer's time zone.", required = false) String timeZone) {
		try {
			ZoneId zone = ToolText.isBlank(timeZone) ? ZoneId.systemDefault() : ZoneId.of(timeZone.trim());
			ToolText.announce("Checked", "current date & time (" + zone + ")");
			return ZonedDateTime.now(zone).format(FORMAT);
		} catch (DateTimeException exception) {
			return "ERROR: unknown time zone '" + timeZone + "'. Use an IANA name such as Europe/London.";
		}
	}

	@Tool(description = "Add or subtract days from a date and return the result with its weekday. "
			+ "Use it for questions like 'what date is 10 days from now' or 'what weekday is 2027-01-15'. "
			+ "Pass a negative number of days to go back in time.")
	public String calculateDate(
			@ToolParam(description = "Start date as yyyy-MM-dd. Leave empty for today.", required = false) String startDate,
			@ToolParam(description = "Number of days to add. Use a negative number to subtract.") int days) {
		try {
			LocalDate base = ToolText.isBlank(startDate) ? LocalDate.now() : LocalDate.parse(startDate.trim());
			LocalDate result = base.plusDays(days);
			ToolText.announce("Calculated", "date " + base + " " + (days >= 0 ? "+" : "") + days + "d");
			return result + " (" + result.getDayOfWeek() + ")";
		} catch (DateTimeParseException exception) {
			return "ERROR: the start date must look like yyyy-MM-dd, for example 2027-01-15.";
		}
	}
}
