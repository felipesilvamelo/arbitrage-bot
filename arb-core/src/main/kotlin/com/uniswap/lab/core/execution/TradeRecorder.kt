package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal

/**
 * Port (interface) para gravação assíncrona de trades executados.
 *
 * Implementado por [com.uniswap.lab.persistence.TradeRecordingService] no módulo arb-persistence.
 * Injetado em [HedgedExecutionService] de forma opcional para fire-and-forget
 * sem impactar a latência do loop principal.
 */
interface TradeRecorder {
    fun record(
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
        tradeType:    CexTradeType = CexTradeType.SPOT,
    )
}
