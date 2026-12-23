package org.myorg.dispatchpay.platform.app;

import java.util.Locale;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Builds of the mobile app the API still serves, per platform. Builds are the {@code +N} of the app
 * version (Android {@code versionCode}), never version names. Set through environment variables, so a
 * change needs a restart but no new release.
 *
 * @param platforms policy per platform ({@code android}); an unknown platform gets {@value #DEFAULT_PLATFORM}'s
 */
@Validated
@ConfigurationProperties("dispatchpay.app-version")
public record AppVersionProperties(@NotNull Map<String, @NotNull @Valid Platform> platforms) {

    public static final String DEFAULT_PLATFORM = "android";

    /**
     * @param minSupportedBuild requests from an older build are refused with {@code 426 APP_UPDATE_REQUIRED}
     * @param latestBuild       newest published build; the app may offer an optional update below it
     * @param storeUrl          where to update the app; blank means none
     */
    public record Platform(@Min(1) int minSupportedBuild, @Min(1) int latestBuild, String storeUrl) {

        public Platform {
            storeUrl = storeUrl == null || storeUrl.isBlank() ? null : storeUrl.strip();
        }

        @AssertTrue(message = "latest-build must not be below min-supported-build")
        boolean isLatestAtLeastMinimum() {
            return latestBuild >= minSupportedBuild;
        }
    }

    @AssertTrue(message = "a policy for the default platform (android) is required")
    boolean isDefaultPlatformConfigured() {
        return platforms != null && platforms.containsKey(DEFAULT_PLATFORM);
    }

    /** The policy of {@code platform}, falling back to {@value #DEFAULT_PLATFORM} when missing or unknown. */
    public Platform forPlatform(String platform) {
        Platform found = platform == null ? null : platforms.get(platform.strip().toLowerCase(Locale.ROOT));
        return found != null ? found : platforms.get(DEFAULT_PLATFORM);
    }
}
