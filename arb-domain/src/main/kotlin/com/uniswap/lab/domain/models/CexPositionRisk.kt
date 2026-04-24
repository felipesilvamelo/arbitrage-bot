package com.uniswap.lab.domain.models

import java.math.BigDecimal

/**
 * Representa o risco de uma posição em aberto na CEX (ex: Binance Futures).
 */
data class CexPositionRisk(
    val id: String, // format: exchangeId_symbol
    val exchangeId: String,
    val symbol: String,
    val positionAmt: BigDecimal,
    val entryPrice: BigDecimal,
    val markPrice: BigDecimal,
    val liquidationPrice: BigDecimal,
    val unRealizedProfit: BigDecimal,
    val leverage: Int,
    val isolatedMargin: BigDecimal,
    val marginType: String,
    val updateTime: Long,
    var matchedHedgeId: String? = null
)
