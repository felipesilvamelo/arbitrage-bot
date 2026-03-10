package com.uniswap.lab.cex

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal

@Service
class CexFeeProvider(private val cex: CexTradeClient) {
    private val log = LoggerFactory.getLogger(CexFeeProvider::class.java)

    @Volatile private var cachedFee: BigDecimal = BigDecimal("0.001")
    @Volatile private var lastFetchMs: Long = 0L
    private val TTL_MS = 3_600_000L

    fun getTakerFeeRate(): BigDecimal {
        val now = System.currentTimeMillis()
        if (now - lastFetchMs > TTL_MS) refresh()
        return cachedFee
    }

    fun refresh() {
        try {
            val fee = cex.getTakerFeeRate()
            if (fee != null && fee > BigDecimal.ZERO) {
                cachedFee = fee
                lastFetchMs = System.currentTimeMillis()
                log.info("[FEE] OKX taker fee atualizado: {}%",
                    fee.multiply(BigDecimal("100")).setScale(4, java.math.RoundingMode.HALF_UP))
            }
        } catch (e: Exception) {
            log.warn("[FEE] Falha ao buscar taker fee — mantendo {}: {}", cachedFee, e.message)
        }
    }
}
