package org.myorg.dispatchpay.iam.auth;

import org.myorg.dispatchpay.support.CapturingEmailSender;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Drives the /v1/auth endpoints from tests. */
final class AuthTestClient {

    static final String DEFAULT_IP = "203.0.113.10";

    private final MockMvc mockMvc;
    private final CapturingEmailSender emailSender;
    private final JsonMapper json = JsonMapper.builder().build();

    AuthTestClient(MockMvc mockMvc, CapturingEmailSender emailSender) {
        this.mockMvc = mockMvc;
        this.emailSender = emailSender;
    }

    ResultActions requestOtp(String email) throws Exception {
        return requestOtp(email, DEFAULT_IP);
    }

    ResultActions requestOtp(String email, String ip) throws Exception {
        return post("/v1/auth/otp/request", "{\"email\":\"" + email + "\"}", ip);
    }

    ResultActions verify(String email, String code) throws Exception {
        return post("/v1/auth/otp/verify",
                "{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"deviceId\":\"device-0001\"}", DEFAULT_IP);
    }

    ResultActions refresh(String refreshToken) throws Exception {
        return post("/v1/auth/token/refresh", "{\"refreshToken\":\"" + refreshToken + "\"}", DEFAULT_IP);
    }

    ResultActions revokeSessions(JsonNode caller, String body) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post("/v1/sessions/revoke")
                .header("Authorization", "Bearer " + caller.get("accessToken").asString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    ResultActions whoAmI(JsonNode caller) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get("/v1/test/whoami")
                .header("Authorization", "Bearer " + caller.get("accessToken").asString()));
    }

    /** Requests and verifies an email OTP; returns the token response. */
    JsonNode signIn(String email) throws Exception {
        requestOtp(email);
        String body = verify(email, emailSender.lastCode(email)).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private ResultActions post(String path, String body, String ip) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                }));
    }
}
