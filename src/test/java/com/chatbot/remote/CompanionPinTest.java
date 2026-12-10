package com.chatbot.remote;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class CompanionPinTest {

	private static final String BACKUP_TOKEN = "remote-profile-test-token-00000000";
	private static final String SESSION = "/api/auth/session";

	@Test
	void startupPinCreatesAProtectedSessionWithoutABackupToken() throws Exception {
		CompanionPin pin = new CompanionPin();
		MockMvc mvc = app("", pin);
		String code = pin.availableCode().orElseThrow();
		assertTrue(code.matches("[0-9]{4}"));

		mvc.perform(get(SESSION)).andExpect(status().isUnauthorized());
		mvc.perform(post(SESSION).header(HttpHeaders.AUTHORIZATION, "Bearer "))
				.andExpect(status().isUnauthorized());
		mvc.perform(pinRequest(code)).andExpect(status().isForbidden());
		mvc.perform(pinRequest(wrongCode(code)).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isUnauthorized());
		var result = mvc.perform(pinRequest(code).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isNoContent())
				.andExpect(cookie().httpOnly("modelflow_session", true))
				.andExpect(cookie().sameSite("modelflow_session", "Strict"))
				.andReturn();
		mvc.perform(get(SESSION).cookie(result.getResponse().getCookie("modelflow_session")))
				.andExpect(status().isNoContent());
		mvc.perform(pinRequest(code).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isGone());
		assertTrue(pin.availableCode().isEmpty());
	}

	@Test
	void fiveFailedAttemptsDisablePinSignInAndLeaveTheBackupAvailable() throws Exception {
		CompanionPin pin = new CompanionPin();
		MockMvc mvc = app(BACKUP_TOKEN, pin);
		String code = pin.availableCode().orElseThrow();
		for (int attempt = 0; attempt < 4; attempt++) {
			mvc.perform(pinRequest(wrongCode(code)).header("X-ModelFlow-Client", "web"))
					.andExpect(status().isUnauthorized());
		}
		mvc.perform(pinRequest(wrongCode(code)).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isTooManyRequests());
		mvc.perform(pinRequest(code).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isTooManyRequests());
		assertTrue(pin.availableCode().isEmpty());
		mvc.perform(post(SESSION).header(HttpHeaders.AUTHORIZATION, "Bearer " + BACKUP_TOKEN))
				.andExpect(status().isNoContent())
				.andExpect(cookie().httpOnly("modelflow_session", true));

		String refreshed = pin.refresh();
		assertNotEquals(code, refreshed);
		mvc.perform(pinRequest(code).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isUnauthorized());
		mvc.perform(pinRequest(refreshed).header("X-ModelFlow-Client", "web"))
				.andExpect(status().isNoContent());
	}

	private static MockMvc app(String token, CompanionPin pin) {
		CompanionSessions sessions = new CompanionSessions();
		return MockMvcBuilders.standaloneSetup(new CompanionSessionController(sessions, pin))
				.addFilters(new RemoteAccessFilter(token, sessions)).build();
	}

	private static MockHttpServletRequestBuilder pinRequest(String code) {
		return post(SESSION + "/pin").contentType(MediaType.APPLICATION_JSON).content("{\"pin\":\"" + code + "\"}");
	}

	private static String wrongCode(String code) {
		return "0000".equals(code) ? "0001" : "0000";
	}
}
