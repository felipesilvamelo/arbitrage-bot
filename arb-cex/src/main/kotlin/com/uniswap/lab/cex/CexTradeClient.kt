package com.uniswap.lab.cex

import java.math.BigDecimal

interface CexTradeClient {
    fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
    ): CexOrderResult

    fun getAccountBalance(currency: String): BigDecimal

    fun getOrder(orderId: String): CexOrderStatus

    fun getOrderByClientId(clientOrderId: String): CexOrderResult?

    fun getBestBidAsk(productId: String): Pair<BigDecimal, BigDecimal>

    fun getTakerFeeRate(): BigDecimal?

    fun cancelOrder(orderId: String): Boolean
}
