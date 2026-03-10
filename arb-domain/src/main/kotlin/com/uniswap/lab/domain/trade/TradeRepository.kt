package com.uniswap.lab.domain.trade

import java.math.BigDecimal

interface TradeRepository {
    fun save(trade: Trade): Trade
    fun findById(id: TradeId): Trade?
    fun findRecent(limit: Int): List<Trade>
    fun countSuccessful(): Long
    fun sumNetProfit(): BigDecimal
}
