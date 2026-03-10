package com.uniswap.lab.core.service

import java.math.BigDecimal

interface TelegramNotifier {
    fun sendTradeNotification(
        side: String,
        amount: BigDecimal,
        deltaUsd: BigDecimal,
        totalUsd: BigDecimal,
        txHash: String,
        gainPct: BigDecimal? = null,
    )
}
