package com.uniswap.lab.app.web.dto

import java.math.BigDecimal

data class BookLiquidityInfo(
    val availableWithin10bps: BigDecimal,
    val bestAsk: BigDecimal,
    val bestBid: BigDecimal,
    val adequateForTradeSize: Boolean,
)

data class DexSizing(
    val usdcRequired: BigDecimal,
    val baseTokenRequired: BigDecimal,
    val ethForGasRequired: BigDecimal,
    val description: String,
)

data class CexSizing(
    val usdtRequired: BigDecimal,
    val baseTokenRequired: BigDecimal,
    val description: String,
)

data class PairSizingResponse(
    val pairId: String,
    val consecutiveTrades: Int,
    val tradeSizeUsd: BigDecimal,
    val currentPriceUsd: BigDecimal,
    val tradeSizeBase: BigDecimal,
    val dex: DexSizing,
    val cex: CexSizing,
    val totalCapitalRequired: BigDecimal,
    val liquidity: BookLiquidityInfo?,
    val warning: String?,
)
