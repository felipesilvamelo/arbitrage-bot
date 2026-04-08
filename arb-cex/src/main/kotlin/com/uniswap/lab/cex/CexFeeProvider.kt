package com.uniswap.lab.cex

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap

/**
 * Provedor de taxa taker por exchange.
 * Usa [ObjectProvider] para quebrar o ciclo de dependência circular:
 * PairEngineConfig → HedgedExecutionService → CexFeeProvider → CexClientRegistry ← PairEngineConfig.
 */
@Service
class CexFeeProvider(private val registryProvider: ObjectProvider<CexClientRegistry>) {
    private val registry get() = registryProvider.getObject()
    private val log = LoggerFactory.getLogger(CexFeeProvider::class.java)

    /** Fallback fee perp-oriented: 0.05% (vs 0.1% spot). Atualizado em runtime via [refresh]. */
    private val DEFAULT_FEE = BigDecimal("0.0005")
    private val TTL_MS       = 3_600_000L   // 1h para taxa real
    private val RETRY_TTL_MS =    60_000L   // 60s backoff após falha de API

    // exchangeId → (cachedFee, lastFetchMs)
    private val cache = ConcurrentHashMap<String, Pair<BigDecimal, Long>>()

    /**
     * Retorna a taxa taker para a exchange especificada.
     * Atualiza do cache se expirado (TTL 1h). Fallback: 0.05% (perp-oriented).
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
            // Perp-only: busca taxa de derivativos explicitamente pelo instType.
            // OKX: instType="SWAP" → contratos perpétuos sem vencimento.
            // Binance: instType="FUTURES" → contratos perpétuos USDM.
            // O instId padrão de cada cliente (ETH-USDT-SWAP / ETHUSDT) é suficiente —
            // a exchange retorna o fee tier da conta para o tipo de instrumento.
            val (instType, instId) = when (exchangeId.uppercase()) {
                "OKX"     -> "SWAP"    to "ETH-USDT"  // instFamily para SWAP na OKX
                "BINANCE" -> "FUTURES" to "ETHUSDT"
                else      -> "SPOT"    to "ETH-USDT"
            }
            val fee = client.getTakerFeeRate(instType, instId)
            if (fee != null && fee > BigDecimal.ZERO) {
                cache[exchangeId] = fee to System.currentTimeMillis()
                log.info("[FEE] {} taker fee ({}): {}%",
                    exchangeId, instType,
                    fee.multiply(BigDecimal("100")).setScale(4, java.math.RoundingMode.HALF_UP))
            } else {
                // Fee fetch retornou null (API indisponível ou sem permissão).
                // Armazena fallback com TTL reduzido (60s) para evitar retry em cada tick.
                val fallback = cache[exchangeId]?.first ?: DEFAULT_FEE
                log.warn("[FEE] Falha ao buscar taker fee de {} — usando fallback {}% (retry em 60s)",
                    exchangeId, fallback.multiply(BigDecimal("100")).setScale(4, java.math.RoundingMode.HALF_UP))
                cache[exchangeId] = fallback to (System.currentTimeMillis() - TTL_MS + RETRY_TTL_MS)
            }
        } catch (e: Exception) {
            val fallback = cache[exchangeId]?.first ?: DEFAULT_FEE
            log.warn("[FEE] Falha ao buscar taker fee de {} — usando fallback {}% (retry em 60s): {}",
                exchangeId, fallback.multiply(BigDecimal("100")).setScale(4, java.math.RoundingMode.HALF_UP), e.message)
            cache[exchangeId] = fallback to (System.currentTimeMillis() - TTL_MS + RETRY_TTL_MS)
        }
    }

    /** Força atualização de todas as exchanges registradas. */
    fun refreshAll() = registry.enabledExchangeIds().forEach { refresh(it) }
}
