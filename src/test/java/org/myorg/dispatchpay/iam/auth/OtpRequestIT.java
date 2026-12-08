package org.myorg.dispatchpay.iam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.iam.auth.otp.OtpService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** M01.S01 gate: abuse limits and OTP secrecy hold; responses never reveal whether a user exists. */
class OtpRequestIT extends IntegrationTest {

    private static final String EMAIL = "user@example.test";

    @Autowired
    OtpService otpService;

    @Autowired
    PlatformTransactionManager transactionManager;

    private AuthTestClient auth;

    @BeforeEach
    void setUp() {
        auth = new AuthTestClient(mockMvc, emailSender);
    }

    @Test
    void acceptsWithGenericResponseAndSendsCode() throws Exception {
        String body = auth.requestOtp(EMAIL)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").value("If the address can receive email, a code has been sent"))
                .andExpect(jsonPath("$.expiresInSeconds").value(300))
                .andExpect(jsonPath("$.resendAfterSeconds").value(30))
                .andReturn().getResponse().getContentAsString();

        String code = emailSender.lastCode(EMAIL);
        assertThat(code).matches("\\d{6}");
        assertThat(body).doesNotContain(code);
    }

    @Test
    void storesOnlyAKeyedHashOfTheCode() throws Exception {
        auth.requestOtp(EMAIL).andExpect(status().isAccepted());
        String code = emailSender.lastCode(EMAIL);

        String stored = jdbc.sql("SELECT code_hash FROM otp_challenge WHERE channel = 'EMAIL' AND recipient = :m")
                .param("m", EMAIL).query(String.class).single();
        assertThat(stored).hasSize(64).doesNotContain(code);
    }

    @Test
    void responseIsIdenticalForRegisteredAndUnknownEmails() throws Exception {
        auth.signIn(EMAIL);
        assertThat(count("user_account")).isEqualTo(1);

        String registered = auth.requestOtp(EMAIL).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String unknown = auth.requestOtp("unknown@example.test").andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();

        assertThat(unknown).isEqualTo(registered);
        assertThat(count("user_account")).as("requesting a code never creates an account").isEqualTo(1);
    }

    @Test
    void rejectsMalformedEmailWithoutSending() throws Exception {
        auth.requestOtp("not-an-email")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        assertThat(emailSender.sends()).isZero();
    }

    @Test
    void resendWithinCooldownIsThrottledThenSupersedesPreviousCode() throws Exception {
        auth.requestOtp(EMAIL).andExpect(status().isAccepted());
        String firstCode = emailSender.lastCode(EMAIL);

        auth.requestOtp(EMAIL)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("TOO_MANY_REQUESTS"));

        backdateChallenges(31);
        auth.requestOtp(EMAIL).andExpect(status().isAccepted());

        assertThat(jdbc.sql("SELECT count(*) FROM otp_challenge WHERE channel = 'EMAIL' AND recipient = :m AND status = 'ACTIVE'")
                .param("m", EMAIL).query(Long.class).single()).isEqualTo(1);
        auth.verify(EMAIL, firstCode).andExpect(status().isUnauthorized());
    }

    @Test
    void limitsRequestsPerEmail() throws Exception {
        for (int i = 0; i < 3; i++) {
            auth.requestOtp(EMAIL).andExpect(status().isAccepted());
            backdateChallenges(31);
        }

        auth.requestOtp(EMAIL).andExpect(status().isTooManyRequests());
    }

    @Test
    void limitsRequestsPerClientIpAcrossEmails() throws Exception {
        for (int i = 0; i < 10; i++) {
            auth.requestOtp("user" + i + "@example.test", "198.51.100.7").andExpect(status().isAccepted());
        }

        auth.requestOtp("late@example.test", "198.51.100.7").andExpect(status().isTooManyRequests());
        auth.requestOtp("late@example.test", "198.51.100.8").andExpect(status().isAccepted());
    }

    @Test
    void providerFailureStillReturnsTheGenericResponse() throws Exception {
        emailSender.failing(true);

        auth.requestOtp(EMAIL)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").value("If the address can receive email, a code has been sent"));
    }

    @Test
    void emailIsNormalizedSoCaseAndSpacesReachTheSameAccount() throws Exception {
        JsonNode first = auth.signIn(EMAIL);

        auth.requestOtp("  User@Example.TEST ").andExpect(status().isAccepted());
        JsonNode second = auth.read(auth.verify("USER@example.test", emailSender.lastCode(EMAIL))
                .andExpect(status().isOk()));

        assertThat(second.get("userId")).isEqualTo(first.get("userId"));
        assertThat(count("user_account")).isEqualTo(1);
    }

    @Test
    void smsCodesAreStillIssuedAndCheckedSeparatelyFromEmail() {
        MobileNumber mobile = MobileNumber.parse("9876543210");
        otpService.request(mobile, null, AuthTestClient.DEFAULT_IP);
        String code = otpSender.lastCode(mobile.e164());

        assertThat(code).matches("\\d{6}");
        assertThat(emailSender.sends()).isZero();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Boolean emailMatched = tx.execute(status -> otpService.verify(EmailAddress.parse(EMAIL), code));
        Boolean smsMatched = tx.execute(status -> otpService.verify(mobile, code));
        assertThat(emailMatched).isFalse();
        assertThat(smsMatched).isTrue();
    }

    private void backdateChallenges(int seconds) {
        jdbc.sql("UPDATE otp_challenge SET created_at = created_at - make_interval(secs => :s)")
                .param("s", seconds).update();
    }
}
