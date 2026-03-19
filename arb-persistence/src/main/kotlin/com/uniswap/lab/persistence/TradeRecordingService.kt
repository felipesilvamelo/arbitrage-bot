package com.uniswap.lab.persistence

import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import com.uniswap.lab.core.execution.TradeRecorder
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.trade.Trade
import com.uniswap.lab.domain.trade.TradeId
import com.uniswap.lab.domain.trade.TradeRepository
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant

@Service
class TradeRecordingService(private val tradeRepository: TradeRepository) : TradeRecorder {
    private val log = LoggerFactory.getLogger(TradeRecordingService::class.java)

    @Async
    override fun record(
        success: Boolean,
        dexTxHash: String?,
        cexOrderId: String?,
        netProfitUsd: BigDecimal,
        pair: String,
        direction: TradeDirection,
        sizeBase: BigDecimal,
        sizeUsd: BigDecimal,
        dexPrice: BigDecimal,
        cexPrice: BigDecimal,
        gasCostUsd: BigDecimal,
        cexFeeUsd: BigDecimal,
        poolFeeUsd: BigDecimal,
        latencyMs: Long,
        tradeType: CexTradeType,
    ) {
        try {
            val trade = Trade(
                id           = TradeId.generate(),
                pair         = pair,
                direction    = direction,
                sizeBase     = sizeBase,
                sizeUsd      = sizeUsd,
                dexPrice     = dexPrice,
                cexPrice     = cexPrice,
                netProfitUsd = netProfitUsd,
                gasCostUsd   = gasCostUsd,
                cexFeeUsd    = cexFeeUsd,
                poolFeeUsd   = poolFeeUsd,
                latencyMs    = latencyMs,
                dexTxHash    = dexTxHash,
                cexOrderId   = cexOrderId,
                success      = success,
                executedAt   = Instant.now(),
                tradeType    = tradeType,
            )
            tradeRepository.save(trade)
        } catch (e: Exception) {
            log.error("[PERSISTENCE] Falha ao gravar trade: {}", e.message)
        }
    }

    /**
     * Persiste o resultado de cada ciclo de hedge publicado pelo [HedgedExecutionService].
     * Grava SUCCESS e SPLIT_FILL; ignora FAILED puro (DEX não confirmou).
     */
    @Async
    @EventListener
    fun onTradeResult(event: TradeResultEvent) {
        if (event.status == TradeStatus.FAILED) return
        record(
            success      = event.status == TradeStatus.SUCCESS,
            dexTxHash    = event.dexTxHash,
            cexOrderId   = event.cexOrderId,
            netProfitUsd = event.netProfitUsd,
            pair         = event.pairId,
            direction    = event.direction,
            sizeBase     = event.sizeBase,
            sizeUsd      = event.sizeUsd,
            dexPrice     = event.dexPrice,
            cexPrice     = event.cexPrice,
            gasCostUsd   = event.gasCostUsd,
            cexFeeUsd    = event.cexFeeUsd,
            poolFeeUsd   = event.poolFeeUsd,
            latencyMs    = event.latencyMs,
            tradeType    = event.tradeType,
        )
    }

    @Async
    @EventListener
    fun onHedgeClosed(event: HedgeClosedEvent) {
        if (!event.success) return
        try {
            val trade = Trade(
                id           = TradeId.generate(),
                pair         = event.pairId,
                direction    = TradeDirection.DEX_BUY,
                sizeBase     = event.sizeBase,
                sizeUsd      = BigDecimal.ZERO,
                dexPrice     = event.exitDexPrice ?: BigDecimal.ZERO,
                cexPrice     = event.exitCexPrice ?: BigDecimal.ZERO,
                netProfitUsd = event.realizedPnlUsd,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                latencyMs    = event.latencyMs,
                dexTxHash    = event.exitDexTxHash,
                cexOrderId   = event.exitCexOrderId,
                success      = true,
                executedAt   = Instant.now(),
                tradeType    = event.tradeType,
            )
            tradeRepository.save(trade)
        } catch (e: Exception) {
            log.error("[PERSISTENCE] Falha ao gravar HedgeClosed: {}", e.message)
        }
    }
}
