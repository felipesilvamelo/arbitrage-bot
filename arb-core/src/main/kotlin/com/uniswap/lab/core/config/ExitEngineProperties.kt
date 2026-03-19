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
     * Reverte para OPEN para nova tentativa.
     */
    var staleClosingTimeoutMs: Long = 60_000L,
)
