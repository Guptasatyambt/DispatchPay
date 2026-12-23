package org.myorg.dispatchpay.platform.app;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.myorg.dispatchpay.platform.error.ErrorCode;
import org.myorg.dispatchpay.platform.error.ProblemDetailFactory;
import org.myorg.dispatchpay.platform.error.ProblemResponseWriter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses API requests from app builds older than the platform's minimum with
 * {@code 426 APP_UPDATE_REQUIRED}. Runs right after the correlation ID and before security, so an
 * outdated app gets this answer ahead of any 401 or business check. Requests without a readable
 * {@value #BUILD_HEADER} (older builds, tools) pass, as does {@code /v1/app/config} itself.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AppBuildFilter extends OncePerRequestFilter {

    public static final String BUILD_HEADER = "X-App-Build";
    public static final String PLATFORM_HEADER = "X-App-Platform";
    public static final String CONFIG_PATH = "/v1/app/config";

    private final AppVersionProperties properties;
    private final ProblemDetailFactory problems;
    private final ProblemResponseWriter writer;

    public AppBuildFilter(AppVersionProperties properties, ProblemDetailFactory problems,
            ProblemResponseWriter writer) {
        this.properties = properties;
        this.problems = problems;
        this.writer = writer;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/v1/") || path.equals(CONFIG_PATH);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Integer build = parseBuild(request.getHeader(BUILD_HEADER));
        AppVersionProperties.Platform policy = properties.forPlatform(request.getHeader(PLATFORM_HEADER));
        if (build != null && build < policy.minSupportedBuild()) {
            ProblemDetail problem = problems.create(ErrorCode.APP_UPDATE_REQUIRED,
                    "This version of the app is no longer supported; update it to continue");
            problem.setProperty("minSupportedBuild", policy.minSupportedBuild());
            problem.setProperty("latestBuild", policy.latestBuild());
            problem.setProperty("storeUrl", policy.storeUrl());
            writer.write(response, problem);
            return;
        }
        chain.doFilter(request, response);
    }

    private static Integer parseBuild(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(header.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
