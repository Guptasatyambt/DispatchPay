package org.myorg.dispatchpay.platform.config;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.parameters.QueryParameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.tags.Tag;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.platform.app.AppBuildFilter;
import org.myorg.dispatchpay.platform.pagination.PageQuery;
import org.myorg.dispatchpay.platform.web.CorrelationId;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.customizers.GlobalOperationCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import tools.jackson.databind.JsonNode;

/**
 * OpenAPI description of the HTTP API, one group per module (M00–M13) plus {@code all}; M00's
 * cross-cutting conventions are in the API description and shared components. Served at
 * {@code /v3/api-docs[/{group}]} and {@code /swagger-ui.html} only where
 * {@code springdoc.api-docs.enabled} is true.
 */
@Configuration(proxyBeanMethods = false)
class OpenApiConfig {

    private static final String BEARER = "bearer";
    private static final String PROBLEM = "Problem";
    private static final String PROBLEM_JSON = "application/problem+json";
    private static final String APP_UPDATE_REQUIRED = "AppUpdateRequired";

    /** Operations open to anonymous callers ({@code METHOD path}); keep in step with {@code SecurityConfig}. */
    private static final Set<String> PUBLIC_OPERATIONS = Set.of(
            "POST /v1/auth/otp/request", "POST /v1/auth/otp/verify", "POST /v1/auth/token/refresh",
            "GET " + AppBuildFilter.CONFIG_PATH);

    private record ApiModule(String group, String title, String description) {
    }

    private static final ApiModule M00 = new ApiModule("m00-platform", "M00 Platform",
            "App version policy: the minimum supported and latest app builds, readable before sign-in.");
    private static final ApiModule M01 = new ApiModule("m01-iam", "M01 Identity & access",
            "Email OTP sign-up and sign-in, profile mobile, sessions, businesses, current access, invitations and workers.");
    private static final ApiModule M02 = new ApiModule("m02-audit", "M02 Audit",
            "Append-only audit history of the selected business.");
    private static final ApiModule M03 = new ApiModule("m03-masters", "M03 Godowns, products & customers",
            "Master data: godowns, products with aliases and unit conversions, customers with aliases.");
    private static final ApiModule M04 = new ApiModule("m04-imports", "M04 Imports",
            "Spreadsheet imports: upload, validate, review errors, commit all-or-nothing.");
    private static final ApiModule M05 = new ApiModule("m05-stock", "M05 Stock ledger",
            "Balances, movements, inwards and adjustments.");
    private static final ApiModule M06 = new ApiModule("m06-orders", "M06 Sales orders",
            "Orders with pricing, tax, discounts and charges; revisions, cancellations, dispatch drafts.");
    private static final ApiModule M07 = new ApiModule("m07-dispatch", "M07 Dispatch & returns",
            "Dispatches, confirmation, reversal, cancellation, settings and two-step returns.");
    private static final ApiModule M08 = new ApiModule("m08-receivables", "M08 Invoices & receivables",
            "Invoices, dispatch links, statements, opening balances, credit notes and adjustments.");
    private static final ApiModule M09 = new ApiModule("m09-payments", "M09 Payment evidence & receipts",
            "Payment claims and proof files (evidence only), cash and cheque receipts, bank accounts, statement imports"
                    + " and bank credits, their allocations and reversals.");

    private static final ApiModule M10 = new ApiModule("m10-matching", "M10 Matching & allocation",
            "Matching candidates and decisions, allocations of payments and credit notes on account to invoices,"
                    + " their reversal, and customer advances.");

    private static final ApiModule M11 = new ApiModule("m11-voice", "M11 Voice commands",
            "Voice transcripts turned into proposals by the private extraction service, clarified and confirmed by the"
                    + " member; nothing changes until confirmation.");

    private static final ApiModule M12 = new ApiModule("m12-sync", "M12 Offline sync",
            "Queued offline commands, the ordered change feed and paged snapshots of what a device may cache.");

    private static final ApiModule M13 = new ApiModule("m13-reports", "M13 Reports, exports & reminders",
            "Receivables reports as of a date, home/sales/payments dashboards, their CSV exports, SMS payment reminder"
                    + " rules, consent and quiet hours, and notifications (in-app messages and SMS delivery status).");

    private static final List<ApiModule> MODULES = List.of(M00, M01, M02, M03, M04, M05, M06, M07, M08, M09, M10, M11,
            M12, M13);

    /** Top-level package under {@code org.myorg.dispatchpay} → module. */
    private static final Map<String, ApiModule> MODULE_BY_PACKAGE = Map.ofEntries(
            Map.entry("platform", M00), Map.entry("iam", M01), Map.entry("audit", M02), Map.entry("godown", M03), Map.entry("catalog", M03),
            Map.entry("customer", M03), Map.entry("imports", M04), Map.entry("stock", M05),
            Map.entry("order", M06), Map.entry("dispatch", M07), Map.entry("receivable", M08),
            Map.entry("payment", M09), Map.entry("voice", M11), Map.entry("sync", M12), Map.entry("report", M13),
            Map.entry("reminder", M13), Map.entry("notification", M13));

    /** Controllers that live outside their module's package. */
    private static final Map<String, ApiModule> MODULE_BY_CONTROLLER = Map.of(
            "org.myorg.dispatchpay.imports.InvoiceImportController", M08,
            "org.myorg.dispatchpay.imports.StatementImportController", M09,
            "org.myorg.dispatchpay.payment.AllocationController", M10,
            "org.myorg.dispatchpay.payment.MatchingController", M10);

    static {
        // Resolved by argument resolvers from headers / query parameters, documented by operationCustomizer.
        // Decimals travel as strings (JacksonConfig).
        SpringDocUtils.getConfig()
                .addRequestWrapperToIgnore(BusinessAccess.class, PageQuery.class)
                .replaceWithSchema(BigDecimal.class, new StringSchema().format("decimal")
                        .pattern("^-?\\d+(\\.\\d+)?$")
                        .example("12.5")
                        .description("Decimal as a plain-notation string; quantities and unit factors carry "
                                + "up to 13 integer and 6 fractional digits"))
                .replaceWithSchema(JsonNode.class, new ObjectSchema()
                        .description("JSON object; see the operation description for its fields"));
    }

    @Bean
    OpenAPI dispatchPayOpenApi() {
        List<Tag> tags = new ArrayList<>();
        for (ApiModule module : MODULES) {
            tags.add(new Tag().name(module.title()).description(module.description()));
        }
        return new OpenAPI()
                .info(new Info()
                        .title("DispatchPay API")
                        .version("v1")
                        .description(CONVENTIONS))
                .tags(tags)
                .addSecurityItem(new SecurityRequirement().addList(BEARER))
                .components(new Components()
                        .addSecuritySchemes(BEARER, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("Access token from POST /v1/auth/otp/verify "
                                        + "or /v1/auth/token/refresh"))
                        .addSchemas(PROBLEM, problemSchema())
                        .addResponses(APP_UPDATE_REQUIRED, new ApiResponse()
                                .description("This app build is below the minimum supported build "
                                        + "(code APP_UPDATE_REQUIRED); minSupportedBuild, latestBuild and "
                                        + "storeUrl say what to install")
                                .content(new Content().addMediaType(PROBLEM_JSON,
                                        new MediaType().schema(new Schema<>()
                                                .$ref("#/components/schemas/" + PROBLEM))))));
    }

    @Bean
    GroupedOpenApi allApis() {
        return GroupedOpenApi.builder().group("all").displayName("All modules (M00–M13)")
                .pathsToMatch("/v1/**").build();
    }

    @Bean
    GroupedOpenApi m00Apis() {
        return group(M00);
    }

    @Bean
    GroupedOpenApi m01Apis() {
        return group(M01);
    }

    @Bean
    GroupedOpenApi m02Apis() {
        return group(M02);
    }

    @Bean
    GroupedOpenApi m03Apis() {
        return group(M03);
    }

    @Bean
    GroupedOpenApi m04Apis() {
        return group(M04);
    }

    @Bean
    GroupedOpenApi m05Apis() {
        return group(M05);
    }

    @Bean
    GroupedOpenApi m06Apis() {
        return group(M06);
    }

    @Bean
    GroupedOpenApi m07Apis() {
        return group(M07);
    }

    @Bean
    GroupedOpenApi m08Apis() {
        return group(M08);
    }

    @Bean
    GroupedOpenApi m09Apis() {
        return group(M09);
    }

    @Bean
    GroupedOpenApi m10Apis() {
        return group(M10);
    }

    @Bean
    GroupedOpenApi m11Apis() {
        return group(M11);
    }

    @Bean
    GroupedOpenApi m12Apis() {
        return group(M12);
    }

    @Bean
    GroupedOpenApi m13Apis() {
        return group(M13);
    }

    /**
     * Names each operation after its controller and method ({@code OrderController.create} →
     * {@code orderCreate}), tags it with its module and documents the headers and query parameters
     * of resolved arguments.
     */
    @Bean
    GlobalOperationCustomizer operationCustomizer() {
        return (operation, handlerMethod) -> {
            operation.setOperationId(operationId(handlerMethod));
            ApiModule module = moduleOf(handlerMethod.getBeanType());
            if (module != null) {
                operation.setTags(new ArrayList<>(List.of(module.title())));
            }
            if (hasParameter(handlerMethod, BusinessAccess.class)) {
                operation.addParametersItem(new HeaderParameter()
                        .name(BusinessAccess.HEADER)
                        .required(true)
                        .description("The selected business; the caller must be a member")
                        .schema(new StringSchema().format("uuid")));
            }
            if (hasParameter(handlerMethod, PageQuery.class)) {
                operation.addParametersItem(new QueryParameter()
                        .name("page")
                        .description("Zero-based page number")
                        .schema(new IntegerSchema().minimum(BigDecimal.ZERO)._default(0)));
                operation.addParametersItem(new QueryParameter()
                        .name("size")
                        .description("Page size, at most " + PageQuery.MAX_SIZE)
                        .schema(new IntegerSchema().minimum(BigDecimal.ONE)
                                .maximum(BigDecimal.valueOf(PageQuery.MAX_SIZE))
                                ._default(PageQuery.DEFAULT_SIZE)));
            }
            return operation;
        };
    }

    /**
     * Marks the public endpoints as anonymous, adds the shared problem response to every operation and
     * the {@code 426} response to every operation the app build is checked on.
     */
    @Bean
    GlobalOpenApiCustomizer problemAndSecurityCustomizer() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            openApi.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
                if (PUBLIC_OPERATIONS.contains(method + " " + path)) {
                    operation.setSecurity(List.of());
                }
                if (!path.equals(AppBuildFilter.CONFIG_PATH) && operation.getResponses() != null) {
                    operation.getResponses().addApiResponse("426", new ApiResponse()
                            .$ref("#/components/responses/" + APP_UPDATE_REQUIRED));
                }
                addProblemResponse(operation);
            }));
        };
    }

    private static GroupedOpenApi group(ApiModule module) {
        return GroupedOpenApi.builder()
                .group(module.group())
                .displayName(module.title())
                .addOpenApiMethodFilter((Method method) -> moduleOf(method.getDeclaringClass()) == module)
                .build();
    }

    private static ApiModule moduleOf(Class<?> controller) {
        ApiModule explicit = MODULE_BY_CONTROLLER.get(controller.getName());
        if (explicit != null) {
            return explicit;
        }
        String base = "org.myorg.dispatchpay.";
        String name = controller.getPackageName();
        if (!name.startsWith(base)) {
            return null;
        }
        String top = name.substring(base.length()).split("\\.", 2)[0];
        return MODULE_BY_PACKAGE.get(top);
    }

    private static String operationId(HandlerMethod handlerMethod) {
        String controller = handlerMethod.getBeanType().getSimpleName().replaceFirst("Controller$", "");
        String method = handlerMethod.getMethod().getName();
        return Character.toLowerCase(controller.charAt(0)) + controller.substring(1)
                + Character.toUpperCase(method.charAt(0)) + method.substring(1);
    }

    private static boolean hasParameter(HandlerMethod handlerMethod, Class<?> type) {
        return Arrays.stream(handlerMethod.getMethodParameters())
                .anyMatch(parameter -> type.equals(parameter.getParameterType()));
    }

    private static void addProblemResponse(Operation operation) {
        if (operation.getResponses() == null || operation.getResponses().containsKey("default")) {
            return;
        }
        operation.getResponses().addApiResponse("default", new ApiResponse()
                .description("Error as RFC 9457 problem details; see the API description for status codes")
                .content(new Content().addMediaType(PROBLEM_JSON,
                        new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + PROBLEM)))));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema<?> problemSchema() {
        Schema fieldError = new ObjectSchema()
                .addProperty("field", new StringSchema())
                .addProperty("message", new StringSchema());
        return new ObjectSchema()
                .description("RFC 9457 problem details with DispatchPay extensions")
                .addProperty("type", new StringSchema().format("uri"))
                .addProperty("title", new StringSchema())
                .addProperty("status", new IntegerSchema())
                .addProperty("detail", new StringSchema())
                .addProperty("instance", new StringSchema().format("uri"))
                .addProperty("code", new StringSchema().description("Stable machine-readable error code (ErrorCode)"))
                .addProperty("correlationId", new StringSchema().description("Echo of " + CorrelationId.HEADER))
                .addProperty("timestamp", new StringSchema().format("date-time"))
                .addProperty("errors", new ArraySchema().items(fieldError)
                        .description("Per-field validation failures (422 VALIDATION_FAILED only)"))
                .addProperty("minSupportedBuild", new IntegerSchema()
                        .description("Oldest app build still served (426 APP_UPDATE_REQUIRED only)"))
                .addProperty("latestBuild", new IntegerSchema()
                        .description("Newest published app build (426 APP_UPDATE_REQUIRED only)"))
                .addProperty("storeUrl", new StringSchema().format("uri").nullable(true)
                        .description("Where to update the app, if configured (426 APP_UPDATE_REQUIRED only)"));
    }

    private static final String CONVENTIONS = """
            Backend API of DispatchPay, modules M00–M13. Pick a module in the definition selector \
            above, or **All modules**.

            ## Conventions (M00)

            - **Authentication**: `Authorization: Bearer <access token>` on every endpoint except \
            `POST /v1/auth/otp/request`, `/v1/auth/otp/verify`, `/v1/auth/token/refresh` and \
            `GET /v1/app/config`. \
            Sign-up and sign-in are the same flow: a code sent to the email. Access \
            tokens last 15 minutes; refresh with the refresh token. Revoked sessions get `401` immediately.
            - **Profile**: a mobile is required (not verified) before any business use. Until it is added \
            with `PUT /v1/iam/me/mobile`, business-scoped endpoints, creating a business and accepting \
            an invitation answer `403 PROFILE_INCOMPLETE`.
            - **Tenant selection**: business-scoped endpoints require `X-Business-Id`. Missing → \
            `422 BUSINESS_NOT_SELECTED`; a business you do not belong to → `404 NOT_FOUND`; suspended \
            membership → `403 MEMBERSHIP_SUSPENDED`. Permissions are checked per request.
            - **Idempotency**: mutating commands take an `Idempotency-Key` header. The same key with the \
            same body replays the stored response with `Idempotency-Replayed: true`; a different body → \
            `409 IDEMPOTENCY_KEY_REUSED`. Failed commands are not stored.
            - **Errors**: `application/problem+json` (RFC 9457) with `code`, `correlationId`, `timestamp` \
            and, for validation, `errors[]`. `401` unauthenticated, `403` access denied, `404` not found \
            (also for other tenants' resources), `409` conflicts and stale `version`, `410` gone, \
            `422` validation, `426` app update required, `429` rate limited (with `Retry-After`).
            - **App version**: the app sends `X-App-Build` (its build number, the `+N` of its version)             and `X-App-Platform` (`android`) on every request. A build below the platform's minimum             gets `426 APP_UPDATE_REQUIRED` before any authentication or business check, with             `minSupportedBuild`, `latestBuild` and `storeUrl` in the body. Requests without the header             are served; an unknown platform is treated as `android`. `GET /v1/app/config` is public             and never answers `426`.
            - **Correlation**: send `X-Correlation-Id` (8–64 chars of `[A-Za-z0-9._-]`) or one is \
            generated; it is echoed on every response and error body.
            - **Pagination**: offset lists take `page` (zero-based) and `size` (default 20, max 100); \
            cursor lists take `cursor` and `size` and return `nextCursor`.
            - **Concurrency**: updates carry the resource `version`; a stale one → `409`.
            - **Time and money**: instants are UTC ISO-8601; dates are ISO `yyyy-MM-dd`; money is \
            integer paise (a JSON number); quantities, unit factors and percentages are decimal \
            strings such as `"12.5"` (up to 13 integer and 6 fractional digits, never exponent \
            notation), so clients keep full precision. Requests may send them as strings or numbers.
            - **Status codes**: creating commands return `201`, other commands `200`, even where this \
            document lists only `200`.
            """;
}
