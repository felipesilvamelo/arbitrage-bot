package com.uniswap.lab.core.monitor

import java.math.BigDecimal

interface PriceFeed {
    fun getLatestPrice(): BigDecimal?

    /** Último preço para [productId] (ex: "LINK-USDT"). Default null — implementado por OkxPriceFeed. */
    fun getLatestPriceFor(productId: String): BigDecimal? = null
}
