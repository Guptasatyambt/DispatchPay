package org.myorg.dispatchpay.platform.app;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.platform.web.CorrelationId;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/** Test policy (application-test.yml): android minimum build 10, latest 15. */
class AppVersionIT extends IntegrationTest {

    private static final String STORE_URL = "https://play.google.com/store/apps/details?id=app.dispatchpay.test";

    @Test
    void configIsPublicAndReturnsThePolicy() throws Exception {
        mockMvc.perform(get("/v1/app/config").param("platform", "android"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minSupportedBuild").value(10))
                .andExpect(jsonPath("$.latestBuild").value(15))
                .andExpect(jsonPath("$.storeUrl").value(STORE_URL));
    }

    @Test
    void configDefaultsAndUnknownPlatformsToAndroid() throws Exception {
        mockMvc.perform(get("/v1/app/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minSupportedBuild").value(10));
        mockMvc.perform(get("/v1/app/config").param("platform", "ios"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minSupportedBuild").value(10));
    }

    @Test
    void configIsNeverRefusedForAnOldBuildOrAStaleToken() throws Exception {
        mockMvc.perform(get("/v1/app/config")
                        .header(AppBuildFilter.BUILD_HEADER, "3")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer expired.or.garbage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latestBuild").value(15));
    }

    @Test
    void oldBuildGets426BeforeAuthenticationAndBusinessChecks() throws Exception {
        mockMvc.perform(get("/v1/godowns")
                        .header(AppBuildFilter.BUILD_HEADER, "9")
                        .header(AppBuildFilter.PLATFORM_HEADER, "android")
                        .header(CorrelationId.HEADER, "update-check-1"))
                .andExpect(status().is(426))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("APP_UPDATE_REQUIRED"))
                .andExpect(jsonPath("$.status").value(426))
                .andExpect(jsonPath("$.correlationId").value("update-check-1"))
                .andExpect(jsonPath("$.minSupportedBuild").value(10))
                .andExpect(jsonPath("$.latestBuild").value(15))
                .andExpect(jsonPath("$.storeUrl").value(STORE_URL));
    }

    @Test
    void unknownOrMissingPlatformIsCheckedAsAndroid() throws Exception {
        mockMvc.perform(get("/v1/godowns")
                        .header(AppBuildFilter.BUILD_HEADER, "9")
                        .header(AppBuildFilter.PLATFORM_HEADER, "windows-phone"))
                .andExpect(status().is(426));
        mockMvc.perform(get("/v1/godowns").header(AppBuildFilter.BUILD_HEADER, "9"))
                .andExpect(status().is(426));
    }

    /** These reach the usual checks: anonymous, so 401. */
    @ParameterizedTest
    @ValueSource(strings = {"10", "15", "99", "", "not-a-number", "1.0.0"})
    void supportedOrUnreadableBuildsPassThrough(String build) throws Exception {
        mockMvc.perform(get("/v1/godowns").header(AppBuildFilter.BUILD_HEADER, build))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void requestWithoutBuildHeaderPassesThrough() throws Exception {
        mockMvc.perform(get("/v1/godowns"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void nonApiPathsAreNotChecked() throws Exception {
        mockMvc.perform(get("/actuator/health/liveness").header(AppBuildFilter.BUILD_HEADER, "1"))
                .andExpect(status().isOk());
    }
}
