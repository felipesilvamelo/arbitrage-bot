package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Configurações de log para eventos de skip da engine de arbitragem.
 *
 * Configuradas via `arbitrage.logging` no application.yml.
 *
 * Exemplo:
 * ```yaml
 * arbitrage:
 *   logging:
 *     skip-logs-enabled: true
 *     skip-log-interval-ms: 5000
 *     status-log-interval-ms: 60000
 * ```
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.logging")
data class ArbitrageLoggingConfig(
    /**
     * Ativa logs SKIP[*] — exibe o motivo de cada tick descartado.
     * Desativar em produção estável para reduzir volume de logs.
     */
    var skipLogsEnabled: Boolean = true,

    /**
     * Intervalo mínimo entre logs SKIP[*] repetidos do mesmo motivo (ms).
     * Evita spam em ticks de alta frequência.
     */
    var skipLogIntervalMs: Long = 5_000L,

    /**
     * Intervalo mínimo entre logs de saldo insuficiente (ms).
     * Default: 60 s (era 600 s hardcoded).
     */
    var statusLogIntervalMs: Long = 60_000L,
)
