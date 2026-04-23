package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealthUpdated
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Listener que aciona o [GlobalKillSwitch] quando a margem livre da CEX
 * atinge nível crítico (Onda 2 — leverage 2x).
 *
 * Invariante:
 *  - Quando `marginRatio < criticalMarginRatio` (default 0.15 = 15% livre),
 *    invoca [GlobalKillSwitch.trip] com motivo descritivo.
 *  - O [com.uniswap.lab.core.exit.ExitEngineService] já consulta
 *    [GlobalKillSwitch.isKillSwitchTriggered] no início de cada tick e força
 *    o fechamento de TODAS as PERPs abertas — reutilizamos esse fluxo.
 *
 * Estritamente desacoplado do hot-path: roda em thread Spring Event
 * (publicação assíncrona via [com.uniswap.lab.cex.CexAccountHealthService]).
 *
 * Idempotente — múltiplos eventos abaixo do threshold disparam apenas um trip
 * (kill-switch é one-way; só restart limpa).
 */
@Component
class MarginCriticalKillSwitchListener(
    private val killSwitch: GlobalKillSwitch,
    @Value("\${arbitrage.risk.critical_margin_ratio:0.15}")
    private val criticalMarginRatio: BigDecimal = BigDecimal("0.15"),
) {
    private val log = LoggerFactory.getLogger(MarginCriticalKillSwitchListener::class.java)

    @EventListener
    fun onHealthUpdate(event: CexAccountHealthUpdated) {
        // Short-circuit quando o kill-switch já está acionado: evita log.error repetido
        // a cada 30s de snapshot (scheduler do CexAccountHealthService).
        if (killSwitch.isKillSwitchTriggered()) return

        val health = event.health
        if (health.marginRatio < criticalMarginRatio) {
            val reason = "Margem CEX crítica em ${health.exchangeId}: " +
                "ratio=${health.marginRatio} < threshold=${criticalMarginRatio} " +
                "(equity=\$${health.accountEquityUsd}, mmr=\$${health.maintenanceMarginUsd})"
            log.error("🚨 [MARGIN-CRITICAL] {} — acionando kill-switch emergencial", reason)
            killSwitch.trip(reason)
        }
    }
}
