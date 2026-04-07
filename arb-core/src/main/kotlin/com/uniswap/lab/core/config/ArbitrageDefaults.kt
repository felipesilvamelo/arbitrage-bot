package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Valores default globais de arbitragem — usados como fallback quando um par
 * não tem configuração específica no banco de dados.
 *
 * Configurados via `arbitrage.defaults` no application.yml.
 *
 * Por par, estes valores podem ser sobrescritos em [PairConfig]:
 *  - [tradeSizeFactor] → substituído por `pair.tradeSizeUsd` (valor fixo em USD)
 *  - [minNetProfitUsd] → substituído por `pair.minNetProfitUsd`
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.defaults")
data class ArbitrageDefaults(
    /** Fração do saldo disponível usada por trade (ex: 0.30 = 30%). */
    var tradeSizeFactor: BigDecimal = BigDecimal("0.30"),

    /** Lucro líquido mínimo por trade em USD. */
    var minNetProfitUsd: BigDecimal = BigDecimal("0.25"),

    /**
     * Tolerância máxima de slippage em basis points para o swap DEX.
     * Convertido para sqrtPriceLimitX96 no [TransactionFactory].
     * Muito baixo (< 50): reverts em mercados movimentados.
     * Muito alto (> 300): risco de execução a preço degradado.
     */
    var slippageBps: Int = 200,

    /**
     * Se verdadeiro, rejeita imediatamente oportunidades de arbitragem (PERP) onde
     * a taxa de funding (Funding Fee) atual da corretora cobra da posição a ser aberta.
     * Ignora o fato de o custo estar embutido no lucro mínimo: se está cobrando, aborta.
     */
    var strictFundingEntry: Boolean = false,
)
