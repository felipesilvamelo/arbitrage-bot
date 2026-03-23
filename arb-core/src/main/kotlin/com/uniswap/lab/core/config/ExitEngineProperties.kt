package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Configurações do Exit Engine via `arbitrage.exit.*` no application.yml.
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.exit")
data class ExitEngineProperties(
    /** Liga/desliga o Exit Engine completamente. Default: true. */
    var enabled: Boolean = true,

    /**
     * Intervalo de verificação em ms. Default: 5000ms (5s).
     * fixedDelay: o próximo tick só começa após o atual terminar.
     */
    var checkIntervalMs: Long = 5_000L,

    /**
     * P&L mínimo esperado para acionar o fechamento em USD.
     * Deve cobrir ao menos o custo de gas da saída.
     */
    var minExitProfitUsd: BigDecimal = BigDecimal("0.50"),

    /**
     * Idade máxima de uma posição OPEN antes de fechar independente do P&L.
     * null = desabilitado.
     */
    var maxPositionAgeMs: Long? = 3_600_000L,

    /**
     * Timeout para posições presas em CLOSING (ms).
     * Reverte para OPEN para nova tentativa de fechamento.
     * Default: 60s — uma posição que ficou em CLOSING sem resolver em 60s
     * provavelmente teve o processo reiniciado no meio da execução.
     */
    var staleClosingTimeoutMs: Long = 60_000L,

    /**
     * Limite de perda acumulada por sessão (desde o último restart) em USD.
     * Quando [sessionNetPnl] cair abaixo de -[dailyLossLimitUsd], todos os
     * ArbEngines entram em cooldown permanente (requer restart manual).
     * null = desabilitado (sem limite de perda). Default: null (desabilitado).
     *
     * Recomendação para produção: 2-5% do capital operacional.
     * Ex: $50_000 TVL → dailyLossLimitUsd = 1000.0
     */
    var dailyLossLimitUsd: BigDecimal? = null,

    /**
     * Número máximo de posições PERP abertas simultaneamente em todos os pares.
     * Ao atingir o limite, novos trades PERP são rejeitados até que posições
     * existentes sejam fechadas pelo ExitEngine.
     * Default: 5 — conservador para início de operação.
     */
    var maxConcurrentPerpPositions: Int = 5,

    /**
     * Limite máximo de perda não-realizada (funding fees acumuladas) em USD para posições PERP.
     * Quando atingido, a posição é fechada de emergência independente do P&L estimado de saída.
     * Protege contra liquidação pela exchange em cenários de funding adverso prolongado.
     * Default: $50.00
     */
    var perpMaxUnrealizedLossUsd: BigDecimal = BigDecimal("50.00"),
)
