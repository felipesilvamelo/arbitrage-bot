package com.uniswap.lab.core.risk

/**
 * Interface para verificação do kill-switch global de P&L.
 *
 * Implementada por [com.uniswap.lab.engine.SessionPnlAggregator] no módulo arb-engine.
 * Consumida por [com.uniswap.lab.core.exit.ExitEngineService] no módulo arb-core
 * para forçar fechamento emergencial de PERPs quando o limite de perda é atingido.
 */
interface GlobalKillSwitch {
    /** Retorna true se o bot deve parar de operar (dailyLossLimit excedido). */
    fun isKillSwitchTriggered(): Boolean
}
