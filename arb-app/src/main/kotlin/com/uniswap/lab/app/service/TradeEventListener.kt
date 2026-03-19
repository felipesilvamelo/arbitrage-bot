package com.uniswap.lab.app.service

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component

/**
 * Ouvinte de eventos de trade em arb-app.
 *
 * Responsabilidades (separadas do hot-path de execução):
 *  1. Atualiza o cache de saldos CEX após qualquer trade confirmado (SUCCESS ou SPLIT_FILL).
 *  2. Atualiza o cache de saldos CEX após fechamento de posição hedge (HedgeClosedEvent).
 *
 * Executado de forma assíncrona via [@Async], evitando que I/O de CEX bloqueie
 * o thread de execução do motor de arbitragem.
 */
@Component
class TradeEventListener(
    private val cexInventory: CexInventoryService,
) {
    private val log = LoggerFactory.getLogger(TradeEventListener::class.java)

    /**
     * Atualiza o cache de saldos CEX após qualquer trade confirmado.
     * Garante que o próximo tick do engine leia saldos frescos sem bloquear o ciclo atual.
     */
    @Async
    @EventListener
    fun onTradeResult(event: TradeResultEvent) {
        if (event.status == TradeStatus.FAILED) return
        try {
            if (event.status == TradeStatus.SUCCESS) {
                log.info(
                    "[TRADE-LISTENER] Trade confirmado: pair={} direction={} tradeType={} net=\${}",
                    event.pairId, event.direction.label,
                    event.tradeType,
                    event.netProfitUsd,
                )
            }
            cexInventory.refreshBalances()
        } catch (e: Exception) {
            log.warn("[TRADE-LISTENER] Falha ao atualizar saldos CEX após trade {}: {}",
                event.pairId, e.message)
        }
    }

    @Async
    @EventListener
    fun onHedgeClosed(event: HedgeClosedEvent) {
        try {
            if (event.success) {
                log.info(
                    "[TRADE-LISTENER] Posição fechada: pair={} tradeType={} realizedPnl=\${}",
                    event.pairId, event.tradeType, event.realizedPnlUsd,
                )
            }
            cexInventory.refreshBalances()
        } catch (e: Exception) {
            log.warn("[TRADE-LISTENER] Falha ao atualizar saldos após HedgeClosed {}: {}",
                event.pairId, e.message)
        }
    }
}
