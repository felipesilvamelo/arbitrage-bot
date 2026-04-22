package com.uniswap.lab.core.risk

/**
 * Interface para verificação do kill-switch global.
 *
 * Implementada por [com.uniswap.lab.engine.SessionPnlAggregator] no módulo arb-engine.
 * Consumida por [com.uniswap.lab.core.exit.ExitEngineService] no módulo arb-core
 * para forçar fechamento emergencial de PERPs quando o kill-switch dispara.
 *
 * Gatilhos suportados:
 *  1. **P&L diário** — P&L acumulado < `-dailyLossLimitUsd` (Onda 1 — implementação histórica).
 *  2. **Margem crítica** — `marginRatio < 0.15` (Onda 2 — leverage 2x): acionado externamente
 *     via [trip] pelo [MarginCriticalKillSwitchListener] ao receber `CexAccountHealthUpdated`.
 */
interface GlobalKillSwitch {
    /** Retorna true se o bot deve parar de operar (qualquer gatilho ativo). */
    fun isKillSwitchTriggered(): Boolean

    /**
     * Aciona o kill-switch externamente (ex.: gatilho de margem crítica).
     *
     * Idempotente — chamadas subsequentes são no-op.
     * O log emitido pela implementação deve incluir [reason] em português.
     */
    fun trip(reason: String)
}
