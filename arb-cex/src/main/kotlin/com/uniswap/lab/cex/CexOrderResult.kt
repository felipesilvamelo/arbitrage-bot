package com.uniswap.lab.cex

import java.math.BigDecimal

data class CexOrderResult(
    val orderId: String,
    val filled: Boolean,
    val filledSize: BigDecimal,
    val filledValue: BigDecimal,
    val avgFillPrice: BigDecimal,
    val fee: BigDecimal,
)

data class CexOrderStatus(
    val orderId: String,
    val status: String,
    val filledSize: BigDecimal,
)
