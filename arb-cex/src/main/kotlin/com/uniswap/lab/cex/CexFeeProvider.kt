package com.uniswap.lab.cex

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap

@Service
class CexFeeProvider(private val registry: CexClientRegistry) {
    private val log = LoggerFactory.getLogger(CexFeeProvider::class.java)

    private val DEFAULT_FEE = BigDecimal("0.001")
    private val TTL_MS = 3_600_000L

    // exchangeId → (cachedFee, lastFetchMs)
    private val cache = ConcurrentHashMap<String, Pair<BigDecimal, Long>>()

    /**
     * Retorna a taxa taker para a exchange especificada.
     * Atualiza do cache se expirado (TTL 1h). Fallback: 0.1%.
     */
    fun getTakerFeeRate(exchangeId: String): BigDecimal {
        val now = System.currentTimeMillis()
        val cached = cache[exchangeId]
        if (cached == null || now - cached.second > TTL_MS) refresh(exchangeId)
        return cache[exchangeId]?.first ?: DEFAULT_FEE
    }

    fun refresh(exchangeId: String) {
        val client = registry.getClient(exchangeId) ?: return
        try {
            val fee = client.getTakerFeeRate()
            if (fee != null && fee > BigDecimal.ZERO) {
                cache[exchangeId] = fee to System.currentTimeMillis()
                log.info("[FEE] {} taker fee atualizado: {}%",
                    exchangeId,
                    fee.multiply(BigDecimal("100")).setScale(4, java.math.RoundingMode.HALF_UP))
            }
        } catch (e: Exception) {
            log.warn("[FEE] Falha ao buscar taker fee de {} — mantendo {}: {}",
                exchangeId, cache[exchangeId]?.first ?: DEFAULT_FEE, e.message)
        }
    }

    /** Força atualização de todas as exchanges registradas. */
    fun refreshAll() = registry.enabledExchangeIds().forEach { refresh(it) }
}
