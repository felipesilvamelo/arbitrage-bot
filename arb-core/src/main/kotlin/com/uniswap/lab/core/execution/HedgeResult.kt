package com.uniswap.lab.core.execution

import java.math.BigDecimal

data class HedgeResult(
    val success: Boolean,
    val dexTxHash: String?            = null,
    val cexOrderId: String?           = null,
    val dexExecutionPrice: BigDecimal = BigDecimal.ZERO,
    val cexExecutionPrice: BigDecimal = BigDecimal.ZERO,
    val lockedSpreadPct: BigDecimal   = BigDecimal.ZERO,
    val netProfitUsd: BigDecimal      = BigDecimal.ZERO,
    val splitFill: Boolean            = false,
)
