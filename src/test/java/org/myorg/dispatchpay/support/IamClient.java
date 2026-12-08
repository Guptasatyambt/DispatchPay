package org.myorg.dispatchpay.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Drives sign-in, profile, businesses, invitations and business-scoped reads from tests. */
public final class IamClient {

    /** The mobile {@link #signIn} puts on every profile; mobiles are not unique. */
    public static final String DEFAULT_MOBILE = "9876543210";

    private final MockMvc mockMvc;
    private final CapturingEmailSender emailSender;
    private final JsonMapper json = JsonMapper.builder().build();

    public IamClient(MockMvc mockMvc, CapturingEmailSender emailSender) {
        this.mockMvc = mockMvc;
        this.emailSender = emailSender;
    }

    /** Signs up or in by email and adds {@link #DEFAULT_MOBILE} to the profile; returns the token response. */
    public JsonNode signIn(String email) throws Exception {
        JsonNode tokens = signInWithoutMobile(email);
        setMobile(tokens, DEFAULT_MOBILE).andReturn();
        return tokens;
    }

    /** Requests and verifies an email OTP only, leaving the profile as it is; returns the token response. */
    public JsonNode signInWithoutMobile(String email) throws Exception {
        mockMvc.perform(post("/v1/auth/otp/request")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\"}"));
        return read(mockMvc.perform(post("/v1/auth/otp/verify")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"code\":\"" + emailSender.lastCode(email) + "\"}")));
    }

    public ResultActions setMobile(JsonNode caller, String mobile) throws Exception {
        return mockMvc.perform(put("/v1/iam/me/mobile")
                .header("Authorization", bearer(caller))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"mobile\":\"" + mobile + "\"}"));
    }

    public UUID createBusiness(JsonNode owner, String name) throws Exception {
        JsonNode created = read(mockMvc.perform(post("/v1/businesses")
                .header("Authorization", bearer(owner))
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + name + "\"}")));
        return UUID.fromString(created.get("id").asString());
    }

    public ResultActions invite(JsonNode caller, UUID businessId, String email, String idempotencyKey)
            throws Exception {
        return mockMvc.perform(post("/v1/iam/invitations")
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\"}"));
    }

    /** The invite link in the last invitation email to {@code email}, or null. */
    public String lastLink(String email) {
        return emailSender.lastLink(email);
    }

    /** The token of the last invite link emailed to {@code email}, or null. */
    public String lastToken(String email) {
        String link = lastLink(email);
        return link == null ? null : link.substring(link.lastIndexOf('/') + 1);
    }

    public ResultActions accept(JsonNode caller, String token, String idempotencyKey) throws Exception {
        return mockMvc.perform(post("/v1/iam/invitations/accept")
                .header("Authorization", bearer(caller))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + token + "\"}"));
    }

    /** Invites {@code email} and accepts as {@code worker} (signed in with that email); returns the membership id. */
    public UUID addWorker(JsonNode owner, UUID businessId, JsonNode worker, String email) throws Exception {
        invite(owner, businessId, email, newKey());
        JsonNode accepted = read(accept(worker, lastLink(email), newKey()));
        return UUID.fromString(accepted.get("membershipId").asString());
    }

    public ResultActions getScoped(JsonNode caller, UUID businessId, String path) throws Exception {
        return mockMvc.perform(get(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString()));
    }

    public JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    public static String newKey() {
        return "key-" + UUID.randomUUID();
    }

    public static UUID userId(JsonNode tokens) {
        return UUID.fromString(tokens.get("userId").asString());
    }

    public static String bearer(JsonNode tokens) {
        return "Bearer " + tokens.get("accessToken").asString();
    }
}
