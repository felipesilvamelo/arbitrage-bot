package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Configurações da calibração automática de parâmetros por par no startup.
 *
 * Configuradas via `arbitrage.auto-tune` no application.yml.
 *
 * ## Toggle de sobrescrita
 * - [overwrite] = `false` (padrão): calibra apenas parâmetros com valor NULL no banco.
 *   Preserva valores manuais configurados pelo operador e resultados de runs anteriores.
 * - [overwrite] = `true`: força recalibração de todos os parâmetros a cada startup,
 *   sobrescrevendo qualquer valor existente. Útil após mudanças de liquidez relevantes.
 *
 * ## Parâmetros calibrados
 * - [PairConfig.selfArbThresholdPct] — via livro de ordens CEX (threshold de self-arb)
 * - [PairConfig.cexBalanceBufferPct] — via spread natural do livro CEX
 * - [PairConfig.priceImpactEstPct]   — via liquidez real da pool Uniswap V4 (RPC)
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.auto-tune")
data class AutoTuneProperties(
    /**
     * false (padrão) = calibra apenas parâmetros NULL no banco.
     * true = força recalibração em todo startup, sobrescrevendo valores existentes.
     */
    var overwrite: Boolean = false,
)
