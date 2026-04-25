package com.uniswap.lab.domain.models

import java.math.BigDecimal

/**
 * Representa o risco de uma posição em aberto na CEX (ex: Binance Futures, OKX Swap).
 *
 * Value object imutável — seguindo CLAUDE.md §3, data classes de domínio usam
 * apenas `val`. Enriquecimento (ex: matchedHedgeId) deve ser feito via [copy].
 */
data class CexPositionRisk(
    val id: String, // formato: exchangeId_symbol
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
    val matchedHedgeId: String? = null,
)
