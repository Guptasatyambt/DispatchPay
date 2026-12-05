package org.myorg.dispatchpay.platform.config;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.StreamWriteFeature;

/**
 * Decimals (quantities, unit factors, percentages) are written as plain-notation JSON strings
 * ({@code "1000"}, {@code "12.345678"}, never {@code 1E+3}): clients such as Dart read JSON numbers
 * as doubles, which hold about 15–16 significant digits against the 19 a quantity may carry.
 * Requests may send decimals as strings or numbers. Integers (money in paise, versions, counts) stay
 * JSON numbers.
 */
@Configuration(proxyBeanMethods = false)
class JacksonConfig {

    @Bean
    JsonMapperBuilderCustomizer decimalsAsStrings() {
        return builder -> builder
                .withConfigOverride(BigDecimal.class,
                        override -> override.setFormat(JsonFormat.Value.forShape(JsonFormat.Shape.STRING)))
                .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN);
    }
}
