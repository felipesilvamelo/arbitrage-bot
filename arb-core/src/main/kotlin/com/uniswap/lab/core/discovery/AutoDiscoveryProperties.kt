package com.uniswap.lab.core.discovery

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configurações do Bot Caçador — [MarketDiscoveryJob].
 *
 * Todas as props são sobreponíveis via application.yml ou variáveis de ambiente.
 *
 * Exemplo de configuração:
 * ```yaml
 * arbitrage:
 *   auto-discovery:
 *     enabled: true
 *     top-n: 30
 *     inst-type: SPOT
 *     interval-ms: 14400000   # 4 horas
 *     exclude-symbols: [USDC, USDT, BUSD, DAI, FDUSD, TUSD, USDD, USDP]
 * ```
 */
@ConfigurationProperties(prefix = "arbitrage.auto-discovery")
data class AutoDiscoveryProperties(
    /** Liga/desliga o Bot Caçador. Quando false, nenhuma thread ou requisição é alocada. */
    val enabled: Boolean = false,
    /** Número de tokens por exchange a considerar no ranking de volume 24h. */
    val topN: Int = 30,
    /** Tipo de mercado a varrer: "SPOT" ou "SWAP". */
    val instType: String = "SPOT",
    /** Intervalo entre varreduras em milissegundos (padrão: 4 horas). */
    val intervalMs: Long = 4 * 60 * 60 * 1_000L,
    /** Tokens a excluir da descoberta (stablecoins, wrapped tokens, etc.). */
    val excludeSymbols: List<String> = listOf(
        "USDC", "USDT", "BUSD", "DAI", "FDUSD", "TUSD", "USDD", "USDP",
        "BTC", "ETH", "WETH", "WBTC",  // pares nativos já monitorados
    ),
)
