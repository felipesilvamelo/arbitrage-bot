package com.uniswap.lab.core.equity

import java.math.BigDecimal

/**
 * Port (interface) para gravação assíncrona de snapshots de equity.
 *
 * Implementado por [com.uniswap.lab.persistence.equity.EquityRecordingService] no módulo arb-persistence.
 * Injetado em [com.uniswap.lab.app.startup.StartupEquityRunner] de forma fire-and-forget
 * sem impactar a latência do startup.
 */
interface EquityRecorder {
    fun record(
        trigger:     String,
        dexUsdc:     BigDecimal?,
        dexTotalUsd: BigDecimal?,
        cexEth:      BigDecimal?,
        cexUsdt:     BigDecimal?,
        cexTotalUsd: BigDecimal?,
        ethPriceUsd: BigDecimal?,
    )
}
