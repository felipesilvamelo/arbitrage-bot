package com.uniswap.lab.core.exchange

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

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

    /** Cache de saldo por símbolo de token (para pares altcoin além de ETH/USDC). */
    private val tokenBalanceCache = ConcurrentHashMap<String, BigDecimal>()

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
     * Retorna o saldo em cache de [symbol], ou null se nunca foi buscado.
     * Não faz chamada de rede — use [refreshBaseBalance] para atualizar.
     */
    fun getBaseBalance(symbol: String): BigDecimal? = tokenBalanceCache[symbol.uppercase()]

    /**
     * Busca o saldo de [symbol] na Coinbase, atualiza o cache e retorna o valor.
     * Retorna null em caso de erro de rede.
     */
    fun refreshBaseBalance(symbol: String): BigDecimal? {
        return try {
            val balance = client.getAccountBalance(symbol)
            tokenBalanceCache[symbol.uppercase()] = balance
            balance
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao atualizar saldo {}: {}", symbol, e.message)
            null
        }
    }

    /**
     * Consulta o taker fee rate atual da conta na Coinbase.
     * @return taxa como BigDecimal (ex: 0.0075 para 0.75%), ou null em caso de erro.
     */
    fun fetchTakerFeeRate(): BigDecimal? = client.getTakerFeeRate()

    /**
     * Scheduled refresh every 60 s. Updates cache and logs current balances.
     */
    @Scheduled(fixedDelay = 60_000)
    fun updateCexMetrics() {
        refreshBalances()
    }
}
