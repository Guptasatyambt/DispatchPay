package org.myorg.dispatchpay.platform.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import io.swagger.v3.oas.annotations.media.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.myorg.dispatchpay.IntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The OpenAPI document of every module group is served anonymously and holds that module's paths.
 * Each document is also written to {@code build/openapi/<group>.json} for API clients.
 */
class OpenApiDocsIT extends IntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "all,             /v1/invoices",
            "m00-platform,    /v1/app/config",
            "m01-iam,         /v1/auth/otp/request",
            "m02-audit,       /v1/audit-events",
            "m03-masters,     /v1/products",
            "m04-imports,     /v1/imports",
            "m05-stock,       /v1/stock/balances",
            "m06-orders,      /v1/orders",
            "m07-dispatch,    /v1/dispatches",
            "m08-receivables, /v1/invoice-imports",
            "m09-payments,    /v1/payment-proofs",
            "m10-matching,    /v1/allocations",
            "m11-voice,       /v1/voice-commands"})
    void groupDocumentIsServedAndExported(String group, String expectedPath) throws Exception {
        String json = mockMvc.perform(get("/v3/api-docs/" + group))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['" + expectedPath + "']").exists())
                .andExpect(jsonPath("$.components.securitySchemes.bearer").exists())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        Path out = Path.of("build", "openapi", group + ".json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, json);
    }

    @ParameterizedTest
    @CsvSource({"m04-imports, /v1/invoice-imports", "m03-masters, /v1/customers/{id}/statement"})
    void endpointsOutsideTheirPackageAreGroupedByModule(String group, String excludedPath) throws Exception {
        mockMvc.perform(get("/v3/api-docs/" + group))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['" + excludedPath + "']").doesNotExist());
    }

    @Test
    void everyOperationHasAUniqueIdAndASummary() throws Exception {
        String json = mockMvc.perform(get("/v3/api-docs/all"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> missingSummary = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<String> duplicateIds = new ArrayList<>();
        JsonNode paths = JsonMapper.builder().build().readTree(json).get("paths");
        for (Map.Entry<String, JsonNode> path : paths.properties()) {
            if (path.getKey().startsWith("/v1/test/")) {
                continue;
            }
            for (Map.Entry<String, JsonNode> operation : path.getValue().properties()) {
                String name = operation.getKey() + " " + path.getKey();
                if (!operation.getValue().hasNonNull("summary")) {
                    missingSummary.add(name);
                }
                if (!ids.add(operation.getValue().path("operationId").asString())) {
                    duplicateIds.add(name);
                }
            }
        }
        assertThat(missingSummary).isEmpty();
        assertThat(duplicateIds).isEmpty();
    }

    /**
     * springdoc names schemas by simple class name and silently keeps one of two same-named types,
     * so every type an endpoint reads or writes needs a distinct name ({@code @Schema(name = ...)}).
     */
    @Test
    void everyApiTypeHasADistinctSchemaName() {
        Map<String, Set<Class<?>>> byName = new TreeMap<>();
        Set<Class<?>> seen = new HashSet<>();
        for (HandlerMethod handler : handlerMapping.getHandlerMethods().values()) {
            if (!handler.getBeanType().getPackageName().startsWith(API_PACKAGE)
                    || handler.getBeanType().getPackageName().startsWith(API_PACKAGE + "support")) {
                continue;
            }
            collect(handler.getMethod().getGenericReturnType(), seen, byName);
            for (MethodParameter parameter : handler.getMethodParameters()) {
                if (parameter.hasParameterAnnotation(RequestBody.class)) {
                    collect(parameter.getGenericParameterType(), seen, byName);
                }
            }
        }
        byName.values().removeIf(classes -> classes.size() < 2);
        assertThat(byName).isEmpty();
    }

    private static final String API_PACKAGE = "org.myorg.dispatchpay.";

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private static void collect(Type type, Set<Class<?>> seen, Map<String, Set<Class<?>>> byName) {
        if (type instanceof ParameterizedType parameterized) {
            collect(parameterized.getRawType(), seen, byName);
            for (Type argument : parameterized.getActualTypeArguments()) {
                collect(argument, seen, byName);
            }
        } else if (type instanceof GenericArrayType array) {
            collect(array.getGenericComponentType(), seen, byName);
        } else if (type instanceof Class<?> cls) {
            if (cls.isArray()) {
                collect(cls.getComponentType(), seen, byName);
                return;
            }
            if (!cls.getName().startsWith(API_PACKAGE) || !seen.add(cls)) {
                return;
            }
            Schema schema = cls.getAnnotation(Schema.class);
            String name = schema != null && !schema.name().isEmpty() ? schema.name() : cls.getSimpleName();
            byName.computeIfAbsent(name, n -> new HashSet<>()).add(cls);
            for (Field field : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    collect(field.getGenericType(), seen, byName);
                }
            }
        }
    }

    @Test
    void decimalsAreDocumentedAsStringsAndMoneyAsIntegers() throws Exception {
        mockMvc.perform(get("/v3/api-docs/all"))
                .andExpect(jsonPath("$.components.schemas.ConversionRequest.properties.factor.type").value("string"))
                .andExpect(jsonPath("$.components.schemas.ConversionRequest.properties.factor.format").value("decimal"))
                .andExpect(jsonPath("$.components.schemas.ReplaceConversionsRequest.properties.version.type")
                        .value("integer"));
    }

    @Test
    void appUpdateGateIsDocumented() throws Exception {
        mockMvc.perform(get("/v3/api-docs/all"))
                .andExpect(jsonPath("$.paths['/v1/app/config'].get.security").isEmpty())
                .andExpect(jsonPath("$.paths['/v1/app/config'].get.responses['426']").doesNotExist())
                .andExpect(jsonPath("$.paths['/v1/godowns'].get.responses['426'].$ref")
                        .value("#/components/responses/AppUpdateRequired"))
                .andExpect(jsonPath("$.components.responses.AppUpdateRequired").exists())
                .andExpect(jsonPath("$.components.schemas.Problem.properties.minSupportedBuild").exists())
                .andExpect(jsonPath("$.components.schemas.AppConfig.properties.storeUrl").exists());
    }

    @ParameterizedTest
    @CsvSource({"/v1/godowns, get", "/v1/products, get"})
    void businessHeaderIsDocumentedAndResolvedArgumentsAreHidden(String path, String method) throws Exception {
        mockMvc.perform(get("/v3/api-docs/all"))
                .andExpect(jsonPath("$.paths['" + path + "']." + method + ".parameters[*].name")
                        .value(hasItem("X-Business-Id")))
                .andExpect(jsonPath("$.paths['" + path + "']." + method + ".parameters[*].name")
                        .value(not(hasItem("access"))));
    }
}
