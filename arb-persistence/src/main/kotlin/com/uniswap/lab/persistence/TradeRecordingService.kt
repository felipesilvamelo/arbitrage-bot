package com.uniswap.lab.persistence

import com.uniswap.lab.core.execution.TradeRecorder
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.trade.Trade
import com.uniswap.lab.domain.trade.TradeId
import com.uniswap.lab.domain.trade.TradeRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Service
class TradeRecordingService(private val tradeRepository: TradeRepository) : TradeRecorder {
    private val log = LoggerFactory.getLogger(TradeRecordingService::class.java)

    @Async
    override fun record(
        tradeId:      UUID,
        success:      Boolean,
        dexTxHash:    String?,
        cexOrderId:   String?,
        netProfitUsd: BigDecimal,
        pair:         String,
        direction:    TradeDirection,
        sizeBase:     BigDecimal,
        sizeUsd:      BigDecimal,
        dexPrice:     BigDecimal,
        cexPrice:     BigDecimal,
        gasCostUsd:   BigDecimal,
        cexFeeUsd:    BigDecimal,
        poolFeeUsd:   BigDecimal,
        latencyMs:    Long,
    ) {
        try {
            val trade = Trade(
                id           = TradeId(tradeId),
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
            )
            tradeRepository.save(trade)
        } catch (e: Exception) {
            log.error("[PERSISTENCE] Falha ao gravar trade: {}", e.message)
        }
    }
}
