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
        dexUsd: BigDecimal = BigDecimal.ZERO,  // valor total da perna DEX (base + USDC)
        cexUsd: BigDecimal = BigDecimal.ZERO,  // valor total da perna CEX
    )
}
