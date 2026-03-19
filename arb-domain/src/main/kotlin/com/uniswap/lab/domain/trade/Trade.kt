package com.uniswap.lab.domain.trade

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.time.Instant

data class Trade(
    val id: TradeId,
    val pair: String,
    val direction: TradeDirection,
    val sizeBase: BigDecimal,
    val sizeUsd: BigDecimal,
    val dexPrice: BigDecimal,
    val cexPrice: BigDecimal,
    val netProfitUsd: BigDecimal,
    val gasCostUsd: BigDecimal,
    val cexFeeUsd: BigDecimal,
    val poolFeeUsd: BigDecimal,
    val latencyMs: Long,
    val dexTxHash: String?,
    val cexOrderId: String?,
    val success: Boolean,
    val executedAt: Instant,
    /** FIX V15: modalidade de execução CEX. DEFAULT SPOT retrocompatível. */
    val tradeType: CexTradeType = CexTradeType.SPOT,
)
