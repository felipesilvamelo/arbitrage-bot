package com.uniswap.lab.domain.models

data class TradeEvent(
    val event: String,
    val stage: String,
    val timestamp: Long = System.currentTimeMillis(),
    val pair: String,
    val side: String,
    val sizeBase: String,
    val metrics: TradeMetrics? = null,
    val context: TradeContext? = null,
    val error: TradeError? = null
)

data class TradeMetrics(
    val grossProfitUsd: String,
    val gasCostUsd: String,
    val netProfitUsd: String,
    val latencyMs: Long,
    val txHash: String? = null
)

data class TradeContext(
    val wallet: String,
    val ethBalanceBefore: String,
    val usdcBalanceBefore: String,
    val ethBalanceAfter:  String? = null,
    val usdcBalanceAfter: String? = null,
    val usdcAllowance: String,
    val dexPrice: String,
    val sqrtPriceX96: String? = null,
    val sqrtLimit: String? = null,
    val poolFee: Int,
    val poolTickSpacing: Int,
    val cexOrderId: String?      = null,
    val cexFillPrice: String?    = null,
    val cexFee: String?          = null,
    val lockedSpreadPct: String? = null,
)

data class TradeError(
    val reason: String,
    val rawData: String? = null,
    val gasUsed: Long? = null
)
