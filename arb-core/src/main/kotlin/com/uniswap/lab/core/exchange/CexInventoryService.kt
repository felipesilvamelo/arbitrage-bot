package com.uniswap.lab.core.exchange

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

data class CexSnapshot(
    val ethBalance: BigDecimal,
    val usdBalance: BigDecimal,
)

/**
 * Tracks Coinbase CEX balances in-memory.
 *
 * Refreshed after every trade (via [refreshBalances]) and periodically every 60 s
 * via the scheduled [updateCexMetrics]. Balance reads are lock-free (volatile fields).
 *
 * Sempre ativo — [CoinbaseTradeClient] é obrigatório (startup falha sem credenciais Coinbase).
 */
@Service
class CexInventoryService(
    private val client: CoinbaseTradeClient,
) {
    private val log = LoggerFactory.getLogger(CexInventoryService::class.java)

    @Volatile private var _cachedEth: BigDecimal = BigDecimal.ZERO
    @Volatile private var _cachedUsd: BigDecimal = BigDecimal.ZERO

    val cachedEth: BigDecimal get() = _cachedEth
    val cachedUsd: BigDecimal get() = _cachedUsd

    /**
     * Fetches fresh balances from Coinbase and updates the cache.
     * @return the new snapshot, or null on network error.
     */
    fun refreshBalances(): CexSnapshot? {
        return try {
            val eth = client.getAccountBalance("ETH")
            val usd = client.getAccountBalance("USDC")
            _cachedEth = eth
            _cachedUsd = usd
            CexSnapshot(ethBalance = eth, usdBalance = usd)
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao atualizar saldos: {}", e.message)
            null
        }
    }

    /**
     * Returns the current cached snapshot without any network call.
     * Returns null if balances have never been fetched.
     */
    fun snapshot(): CexSnapshot? {
        if (_cachedEth == BigDecimal.ZERO && _cachedUsd == BigDecimal.ZERO) return null
        return CexSnapshot(ethBalance = _cachedEth, usdBalance = _cachedUsd)
    }

    /**
     * Scheduled refresh every 60 s. Updates cache and logs current balances.
     */
    @Scheduled(fixedDelay = 60_000)
    fun updateCexMetrics() {
        val snap = refreshBalances() ?: return
        log.info(
            "[CEX] ETH={} USD={}",
            snap.ethBalance.setScale(6, RoundingMode.HALF_UP),
            snap.usdBalance.setScale(2, RoundingMode.HALF_UP),
        )
    }
}
