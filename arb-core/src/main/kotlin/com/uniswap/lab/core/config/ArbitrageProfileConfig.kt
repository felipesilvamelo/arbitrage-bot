package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

@Component
@ConfigurationProperties(prefix = "arbitrage")
data class ArbitrageProfileConfig(
    var profile: String = "AGGRESSIVE",
    var settings: Map<String, ProfileSettings> = emptyMap(),
) {
    data class ProfileSettings(
        var tradeSizeFactor: BigDecimal = BigDecimal("0.10"),
        var minNetProfitUsd: BigDecimal = BigDecimal("0.20"),
        var slippageBps: Int = 100,
    )

    fun current(): ProfileSettings {
        val key = profile.uppercase()
        return settings[key]
            ?: settings[profile]
            ?: settings.values.firstOrNull()
            ?: ProfileSettings()
    }
}

