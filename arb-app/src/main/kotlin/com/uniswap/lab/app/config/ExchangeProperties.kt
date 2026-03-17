package com.uniswap.lab.app.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuração de exchanges suportadas — lida de `arbitrage.exchanges.*` no application.yml.
 *
 * Cada exchange pode ser habilitada/desabilitada de forma independente.
 * Quando `enabled=false`, os beans da exchange (TradeClient, OrderBookFeed)
 * NÃO são instanciados — zero overhead em runtime.
 *
 * Uso:
 * ```yaml
 * arbitrage:
 *   exchanges:
 *     okx:
 *       enabled: true
 *     binance:
 *       enabled: false
 *       api-key: ${BINANCE_API_KEY:}
 *       secret-key: ${BINANCE_SECRET_KEY:}
 * ```
 */
@ConfigurationProperties("arbitrage.exchanges")
data class ExchangeProperties(
    val okx:     ExchangeConfig = ExchangeConfig(),
    val binance: ExchangeConfig = ExchangeConfig(),
) {
    data class ExchangeConfig(
        val enabled:   Boolean = false,
        val apiKey:    String  = "",
        val secretKey: String  = "",
        /** Apenas OKX requer passphrase. */
        val passphrase: String = "",
    )

    /**
     * Retorna true se a exchange identificada por [exchangeId] está habilitada.
     * Case-insensitive. Exchanges desconhecidas retornam false.
     */
    fun isEnabled(exchangeId: String): Boolean = when (exchangeId.uppercase()) {
        "OKX"     -> okx.enabled
        "BINANCE" -> binance.enabled
        else      -> false
    }
}
