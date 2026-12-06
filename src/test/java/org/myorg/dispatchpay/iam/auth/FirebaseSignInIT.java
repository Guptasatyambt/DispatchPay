package org.myorg.dispatchpay.iam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/** Exchanging a Firebase phone ID token for a session, alongside the server OTP flow. */
class FirebaseSignInIT extends IntegrationTest {

    private static final String MOBILE = "+919876543210";
    private static final String OTHER_MOBILE = "+919812345678";

    private AuthTestClient auth;

    @BeforeEach
    void setUp() {
        auth = new AuthTestClient(mockMvc, otpSender);
    }

    @Test
    void firstSignInCreatesTheUserRecordsTheUidAndIssuesUsableTokens() throws Exception {
        JsonNode tokens = auth.read(signIn(firebaseTokens.issue("uid-1", MOBILE))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.tokenType").value("Bearer")));

        assertThat(firebaseUid(MOBILE)).isEqualTo("uid-1");
        assertThat(count("auth_session")).isEqualTo(1);
        mockMvc.perform(get("/v1/test/whoami")
                        .header("Authorization", "Bearer " + tokens.get("accessToken").asString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(tokens.get("userId").asString()));
    }

    @Test
    void otpAndFirebaseSignInsOfOneMobileShareTheAccount() throws Exception {
        JsonNode viaOtp = auth.signIn(MOBILE);
        JsonNode viaFirebase = auth.read(signIn(firebaseTokens.issue("uid-1", MOBILE)).andExpect(status().isOk()));

        assertThat(viaFirebase.get("userId")).isEqualTo(viaOtp.get("userId"));
        assertThat(count("user_account")).isEqualTo(1);
    }

    @Test
    void uidMovesToTheAccountThatLastSignedInWithIt() throws Exception {
        signIn(firebaseTokens.issue("uid-1", MOBILE)).andExpect(status().isOk());
        signIn(firebaseTokens.issue("uid-1", OTHER_MOBILE)).andExpect(status().isOk());
        signIn(firebaseTokens.issue("uid-2", OTHER_MOBILE)).andExpect(status().isOk());

        assertThat(firebaseUid(MOBILE)).isNull();
        assertThat(firebaseUid(OTHER_MOBILE)).isEqualTo("uid-2");
    }

    @Test
    void unknownTokenIsRejected() throws Exception {
        signIn("not-a-firebase-token")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_FIREBASE_TOKEN"));
        assertThat(count("user_account")).isZero();
    }

    @Test
    void nonIndianPhoneNumberIsRejected() throws Exception {
        signIn(firebaseTokens.issue("uid-1", "+14155550123"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        assertThat(count("user_account")).isZero();
    }

    @Test
    void disabledAccountCannotSignIn() throws Exception {
        auth.signIn(MOBILE);
        jdbc.sql("UPDATE user_account SET status = 'DISABLED'").update();

        signIn(firebaseTokens.issue("uid-1", MOBILE))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(firebaseUid(MOBILE)).isNull();
    }

    @Test
    void missingTokenIsAValidationError() throws Exception {
        mockMvc.perform(post("/v1/auth/firebase").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void configNamesTheDefaultSignInMethodAnonymously() throws Exception {
        mockMvc.perform(get("/v1/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultSignInMethod").value("FIREBASE"));
    }

    private ResultActions signIn(String idToken) throws Exception {
        return mockMvc.perform(post("/v1/auth/firebase")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idToken\":\"" + idToken + "\",\"deviceId\":\"device-0001\"}"));
    }

    private String firebaseUid(String mobile) {
        return jdbc.sql("SELECT firebase_uid FROM user_account WHERE mobile = :mobile")
                .param("mobile", mobile)
                .query(String.class)
                .optional()
                .orElse(null);
    }
}
