package com.uniswap.lab.core.monitor

import java.math.BigDecimal

interface PriceFeed {
    fun getLatestPrice(): BigDecimal?
}
