package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.util.UUID

/**
 * Port (interface) para gravação assíncrona de trades executados.
 *
 * Implementado por [com.uniswap.lab.persistence.TradeRecordingService] no módulo arb-persistence.
 * Injetado em [HedgedExecutionService] de forma opcional para fire-and-forget
 * sem impactar a latência do loop principal.
 *
 * O [tradeId] é gerado pelo chamador ([HedgedExecutionService]) para que o mesmo
 * UUID possa ser referenciado no snapshot de equity pós-trade.
 */
interface TradeRecorder {
    fun record(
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
    )
}
