package com.uniswap.lab.core.metrics

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthUpdated
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Exporta gauges Prometheus de saúde da conta CEX (Onda 2 — leverage 2x).
 *
 * Métricas (com tag `exchange`):
 *  - `arb.cex.equity.usd`           — patrimônio líquido total da conta
 *  - `arb.cex.margin_ratio`         — relação de margem livre (1.0 = 100% livre, 0.0 = liquidação)
 *  - `arb.cex.free_margin_pct`      — margem livre como percentual (0..100)
 *  - `arb.cex.unrealized_pnl.usd`   — P&L não realizado das posições PERP abertas
 *
 * Atualização event-driven via [CexAccountHealthUpdated] publicado por
 * [com.uniswap.lab.cex.CexAccountHealthService] a cada 30s.
 *
 * Os gauges são registrados sob demanda na primeira observação de cada exchange,
 * eliminando a necessidade de conhecer a lista de exchanges no startup.
 */
@Component
class CexAccountHealthMetrics(private val registry: MeterRegistry) {

    private val snapshots = ConcurrentHashMap<String, AtomicReference<CexAccountHealth>>()

    @EventListener
    fun onHealthUpdate(event: CexAccountHealthUpdated) {
        val exchange = event.health.exchangeId.uppercase()
        val ref = snapshots.computeIfAbsent(exchange) {
            AtomicReference<CexAccountHealth>().also { newRef ->
                newRef.set(event.health)
                registerGauges(exchange, newRef)
            }
        }
        ref.set(event.health)
    }

    private fun registerGauges(exchange: String, ref: AtomicReference<CexAccountHealth>) {
        val tags = Tags.of("exchange", exchange)

        Gauge.builder("arb.cex.equity.usd", ref) { it.get()?.accountEquityUsd?.toDouble() ?: 0.0 }
            .description("Patrimônio líquido total da conta CEX (USD)")
            .tags(tags)
            .register(registry)

        Gauge.builder("arb.cex.margin_ratio", ref) { it.get()?.marginRatio?.toDouble() ?: 0.0 }
            .description("Margin ratio normalizado (1.0 = 100% livre, 0.0 = liquidação)")
            .tags(tags)
            .register(registry)

        Gauge.builder("arb.cex.free_margin_pct", ref) {
            val ratio = it.get()?.marginRatio ?: BigDecimal.ZERO
            ratio.multiply(BigDecimal("100")).setScale(2, RoundingMode.HALF_UP).toDouble()
        }
            .description("Margem livre em % (0..100)")
            .tags(tags)
            .register(registry)

        Gauge.builder("arb.cex.unrealized_pnl.usd", ref) { it.get()?.unrealizedPnlUsd?.toDouble() ?: 0.0 }
            .description("P&L não realizado das posições PERP abertas (USD)")
            .tags(tags)
            .register(registry)
    }
}
