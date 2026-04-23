package com.uniswap.lab.engine

import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import com.uniswap.lab.core.risk.GlobalKillSwitch
import java.util.concurrent.atomic.AtomicReference

/**
 * Agregador global de P&L por sessão — compartilhado entre TODOS os ArbEngines.
 *
 * Resolve o problema de cada engine ter seu próprio [sessionNetPnl]:
 * com 5 pares e dailyLossLimit=$500, o drawdown máximo real era $2.500.
 * Agora todos os engines contribuem para um ÚNICO contador atômico.
 *
 * Thread-safe via [AtomicReference.updateAndGet].
 * Nunca reseta (intencionalmente) — requer restart para zerar.
 *
 * Implementa [GlobalKillSwitch] para ser injetado em módulos que não dependem de arb-engine
 * (ex.: [com.uniswap.lab.core.exit.ExitEngineService]).
 */
class SessionPnlAggregator(
    private val dailyLossLimitUsd: BigDecimal?,
) : GlobalKillSwitch {
    private val log = LoggerFactory.getLogger(SessionPnlAggregator::class.java)

    private val globalNetPnl = AtomicReference(BigDecimal.ZERO)

    @Volatile
    private var killSwitchTriggered = false

    /**
     * Acumula P&L de um trade no agregador global.
     * Chamado por cada ArbEngine após trade bem-sucedido.
     *
     * @param pnl P&L líquido do trade (positivo ou negativo)
     * @return P&L acumulado global atualizado
     */
    fun addPnl(pnl: BigDecimal): BigDecimal {
        return globalNetPnl.updateAndGet { it.add(pnl) }
    }

    /**
     * Verifica se o kill-switch global foi atingido.
     * Pode ser chamado a cada tick por qualquer engine — O(1), sem I/O.
     *
     * @return true se o bot deve parar de operar (dailyLossLimit excedido)
     */
    override fun isKillSwitchTriggered(): Boolean {
        if (killSwitchTriggered) return true
        val limit = dailyLossLimitUsd ?: return false
        if (globalNetPnl.get() < limit.negate()) {
            killSwitchTriggered = true
            log.error(
                "[KILL-SWITCH-GLOBAL] Limite de perda GLOBAL atingido: acumulado=\${} limite=\${}. " +
                "TODOS os engines pausados — reinicie para retomar.",
                globalNetPnl.get().setScale(2, RoundingMode.HALF_UP),
                limit.setScale(2, RoundingMode.HALF_UP),
            )
            return true
        }
        return false
    }

    /** P&L acumulado da sessão (read-only). */
    fun currentPnl(): BigDecimal = globalNetPnl.get()

    /**
     * Aciona o kill-switch externamente — usado pelo gatilho de margem crítica
     * (Onda 2 — leverage 2x). Idempotente.
     *
     * Exemplo: [com.uniswap.lab.core.risk.MarginCriticalKillSwitchListener]
     * dispara quando `marginRatio < 0.15`, forçando o ExitEngine a fechar
     * todas as PERPs no próximo tick.
     */
    override fun trip(reason: String) {
        if (killSwitchTriggered) return
        killSwitchTriggered = true
        log.error("🚨 [KILL-SWITCH-GLOBAL] Acionado externamente: {}", reason)
    }
}
