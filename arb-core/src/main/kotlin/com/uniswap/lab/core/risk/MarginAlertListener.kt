package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthUpdated
import com.uniswap.lab.core.service.AlertNotifier
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Listener Telegram para eventos de margem CEX (Onda 2 — leverage 2x).
 *
 * Estados monitorados (em ordem de severidade):
 *  - **CRITICAL** — `marginRatio < criticalMarginRatio` (default 0.15)
 *  - **WARNING**  — `marginRatio < warningMarginRatio`  (default 0.30)
 *
 * Deduplicação por exchange + severidade: o mesmo alerta não é re-enviado
 * com frequência maior que [dedupWindowMs] (default 5 min). Quando a margem
 * recupera acima do warning, o estado é resetado para permitir novos alertas.
 *
 * Roda em listener Spring desacoplado do hot-path (mesmo barramento de eventos
 * usado por [com.uniswap.lab.core.metrics.CexAccountHealthMetrics] e
 * [MarginCriticalKillSwitchListener]).
 */
@Component
class MarginAlertListener(
    private val alertNotifier: AlertNotifier,
    @Value("\${arbitrage.risk.warning_margin_ratio:0.30}")
    private val warningMarginRatio: BigDecimal = BigDecimal("0.30"),
    @Value("\${arbitrage.risk.critical_margin_ratio:0.15}")
    private val criticalMarginRatio: BigDecimal = BigDecimal("0.15"),
    @Value("\${arbitrage.risk.alert_dedup_window_ms:300000}")
    private val dedupWindowMs: Long = 5 * 60_000L,
) {
    private val log = LoggerFactory.getLogger(MarginAlertListener::class.java)

    private data class AlertState(val severity: String, val timestampMs: Long)

    private val lastAlertByExchange = ConcurrentHashMap<String, AlertState>()

    @EventListener
    fun onHealthUpdate(event: CexAccountHealthUpdated) {
        val health = event.health
        val exchange = health.exchangeId.uppercase()
        val now = System.currentTimeMillis()

        val severity = when {
            health.marginRatio < criticalMarginRatio -> "CRITICAL"
            health.marginRatio < warningMarginRatio  -> "WARNING"
            else -> {
                lastAlertByExchange.remove(exchange)
                return
            }
        }

        val previous = lastAlertByExchange[exchange]
        val shouldEmit = previous == null
            || previous.severity != severity
            || (now - previous.timestampMs) >= dedupWindowMs

        if (!shouldEmit) return

        lastAlertByExchange[exchange] = AlertState(severity, now)

        val title = "Margem CEX $severity em $exchange"
        val body = buildBody(health)
        log.warn("[MARGIN-ALERT][{}] {} — {}", severity, exchange, body.replace("\n", " | "))
        alertNotifier.sendOperationalAlert(severity, title, body)
    }

    private fun buildBody(h: CexAccountHealth): String =
        "marginRatio: <b>${h.marginRatio.setScale(4, RoundingMode.HALF_UP)}</b>\n" +
        "equity: \$${h.accountEquityUsd.setScale(2, RoundingMode.HALF_UP)}\n" +
        "maintenance margin: \$${h.maintenanceMarginUsd.setScale(2, RoundingMode.HALF_UP)}\n" +
        "uPnL: \$${h.unrealizedPnlUsd.setScale(2, RoundingMode.HALF_UP)}"
}
