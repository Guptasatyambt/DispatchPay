package org.myorg.dispatchpay.platform.app;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * App version policy, readable before sign-in. Never answers {@code 426}, so an outdated app can
 * always learn that it must update and where.
 */
@RestController
@RequestMapping("/v1/app")
public class AppConfigController {

    /**
     * @param minSupportedBuild older builds get {@code 426 APP_UPDATE_REQUIRED} on every other endpoint
     * @param latestBuild       newest published build
     * @param storeUrl          where to update the app; {@code null} when not configured
     */
    @Schema(name = "AppConfig")
    public record AppConfigResponse(int minSupportedBuild, int latestBuild, String storeUrl) {
    }

    private final AppVersionProperties properties;

    public AppConfigController(AppVersionProperties properties) {
        this.properties = properties;
    }

    /**
     * Returns the minimum supported and latest app builds of a platform; public, no sign-in or
     * business needed. {@code platform} defaults to {@code android}; an unknown one gets Android's.
     */
    @GetMapping("/config")
    AppConfigResponse config(@RequestParam(required = false) String platform) {
        AppVersionProperties.Platform policy = properties.forPlatform(platform);
        return new AppConfigResponse(policy.minSupportedBuild(), policy.latestBuild(), policy.storeUrl());
    }
}
