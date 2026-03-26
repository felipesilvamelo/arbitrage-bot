package com.uniswap.lab.app.config

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import org.springdoc.core.models.GroupedOpenApi
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Expõe o Swagger UI restrito aos controllers admin.
 * Endpoints internos do Spring (actuator, etc.) não são expostos no schema.
 *
 * UI:      GET /swagger-ui.html
 * Schema:  GET /v3/api-docs/admin-api
 */
@Configuration
class OpenApiConfig {

    @Bean
    fun adminApiGroup(): GroupedOpenApi = GroupedOpenApi.builder()
        .group("admin-api")
        .packagesToScan("com.uniswap.lab.app.web.controller")
        .build()

    @Bean
    fun openApiDefinition(): OpenAPI = OpenAPI()
        .info(
            Info()
                .title("Delta-Neutral Arbitrage Bot Admin API")
                .version("1.0")
                .description(
                    "Admin endpoints para gestão em runtime do motor de arbitragem " +
                    "delta-neutro CEX/DEX (Uniswap V4 / Base mainnet)."
                )
        )
}
