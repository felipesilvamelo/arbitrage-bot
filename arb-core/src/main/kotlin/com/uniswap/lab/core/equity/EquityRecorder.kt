package com.uniswap.lab.core.equity

import java.math.BigDecimal
import java.util.UUID

/**
 * Port (interface) para gravação assíncrona de snapshots de equity.
 *
 * Implementado por [com.uniswap.lab.persistence.equity.EquityRecordingService] no módulo arb-persistence.
 * Injetado em [com.uniswap.lab.app.startup.StartupEquityRunner] (trigger=STARTUP, sourceTradeId=null)
 * e em [com.uniswap.lab.core.execution.HedgedExecutionService] (trigger=TRADE, sourceTradeId=UUID do trade).
 */
interface EquityRecorder {
    fun record(
        trigger:       String,
        dexUsdc:       BigDecimal?,
        dexTotalUsd:   BigDecimal?,
        cexEth:        BigDecimal?,
        cexUsdt:       BigDecimal?,
        cexTotalUsd:   BigDecimal?,
        ethPriceUsd:   BigDecimal?,
        sourceTradeId: UUID? = null,
    )
}
