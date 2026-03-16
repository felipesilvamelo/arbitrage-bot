package com.uniswap.lab.cex

import java.math.BigDecimal

data class BookLevel(
    val price: BigDecimal,
    val quantity: BigDecimal,
)

data class OrderBookDepth(
    val bids: List<BookLevel>,
    val asks: List<BookLevel>,
) {
    val bestBid: BigDecimal get() = bids.firstOrNull()?.price ?: BigDecimal.ZERO
    val bestAsk: BigDecimal get() = asks.firstOrNull()?.price ?: BigDecimal.ZERO
}
