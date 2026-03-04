package com.uniswap.lab.monitor

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Configurações do DiagnosticHeartbeat via `arbitrage.monitor.heartbeat.*`.
 *
 * | Propriedade                                    | Default | Descrição                              |
 * |------------------------------------------------|---------|----------------------------------------|
 * | arbitrage.monitor.heartbeat.enabled            | true    | Liga/desliga o heartbeat inteiro       |
 * | arbitrage.monitor.heartbeat.interval-ms        | 10000   | Intervalo entre emissões (ms)          |
 * | arbitrage.monitor.heartbeat.log-equity         | true    | Inclui Equity estimado no log          |
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.monitor.heartbeat")
data class HeartbeatProperties(
    var intervalMs: Long    = 10_000,
    var logEquity:  Boolean = true,
)
