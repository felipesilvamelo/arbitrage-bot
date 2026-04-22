package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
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
 * Tracks CEX balances in-memory.
 *
 * Refreshed after every trade (via [refreshBalances]) and periodically every 60 s
 * via the scheduled [updateCexMetrics]. Balance reads are lock-free (volatile fields).
 *
 * Sempre ativo — [OkxTradeClient] é obrigatório (startup falha sem credenciais OKX).
 */
@Service
class CexInventoryService(
    private val client: CexTradeClient,
) {
    private val log = LoggerFactory.getLogger(CexInventoryService::class.java)

    @Volatile private var _cachedEth: BigDecimal = BigDecimal.ZERO
    @Volatile private var _cachedUsd: BigDecimal = BigDecimal.ZERO

    val cachedEth: BigDecimal get() = _cachedEth
    val cachedUsd: BigDecimal get() = _cachedUsd

    /** Cache de saldo por símbolo de token (para pares altcoin além de ETH/USDT). */
    private val tokenBalanceCache = ConcurrentHashMap<String, BigDecimal>()

    /**
     * Fetches fresh balances from CEX and updates the cache.
     * @return the new snapshot, or null on network error.
     */
    fun refreshBalances(): CexSnapshot? {
        return try {
            val eth = client.getAccountBalance("ETH")
            val usd = client.getAccountBalance("USDT")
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
     * Busca o saldo de [symbol] no CEX, atualiza o cache e retorna o valor.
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
     * Valida se o saldo em cache é suficiente para o trade, com awareness de PERP.
     *
     * Invariante de Eficiência de Capital:
     * - [CexTradeType.SPOT] + [TradeDirection.DEX_BUY]: exige saldo físico do token base na CEX
     *   (precisamos vender o base token spot para fazer o hedge).
     * - [CexTradeType.PERP] + [TradeDirection.DEX_BUY]: **bypass** — usamos Short perpétuo.
     *   Apenas margem USDT é exigida; o nocional é dividido por `leverage`.
     * - [TradeDirection.DEX_SELL] SPOT: exige USDT total para comprar à vista.
     * - [TradeDirection.DEX_SELL] PERP: exige apenas margem USDT (nocional / leverage).
     *
     * Não faz chamadas de rede — lê apenas o cache em memória (volatile).
     * A atualização do cache é responsabilidade do chamador (ver ArbEngine.checkCexBalance).
     *
     * @param direction         Direção do trade
     * @param tradeType         SPOT ou PERP
     * @param tradeSizeBase     Volume em unidades do token base
     * @param cexAsk            Melhor ask do book (para calcular valor em USDT)
     * @param bufferMultiplier  Multiplicador de segurança de saldo (ex: 1.005)
     * @param minCexQuoteReserve Reserva mínima de USDT configurada no par
     * @param minCexBaseReserve  Reserva mínima de base token configurada no par (SPOT only)
     * @param baseSymbol        Símbolo do token base (ex: "LINK") — usado para lookup SPOT
     * @param leverage          Alavancagem cross margin do par (default 1). Aplicada apenas
     *                          ao branch PERP — SPOT continua exigindo nocional total.
     * @return true se o saldo é suficiente para o trade
     */
    fun hasAdequateBalance(
        direction:           TradeDirection,
        tradeType:           CexTradeType,
        tradeSizeBase:       BigDecimal,
        cexAsk:              BigDecimal,
        bufferMultiplier:    BigDecimal,
        minCexQuoteReserve:  BigDecimal,
        minCexBaseReserve:   BigDecimal,
        baseSymbol:          String,
        leverage:            Int = 1,
    ): Boolean {
        val safeLeverage = leverage.coerceAtLeast(1).toBigDecimal()
        return when {
            direction == TradeDirection.DEX_BUY && tradeType == CexTradeType.PERP -> {
                // Hedge via Short perpétuo: apenas margem USDT necessária.
                // Margem real = (nocional × buffer) / leverage + reserva.
                val snap = snapshot() ?: return false
                val required = tradeSizeBase.multiply(cexAsk)
                    .multiply(bufferMultiplier)
                    .divide(safeLeverage, 8, RoundingMode.HALF_UP)
                    .add(minCexQuoteReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val ok = snap.usdBalance >= required
                if (!ok) log.warn("[CEX][PERP] USDT insuficiente para margem — disp={} req={} lev={}x",
                    snap.usdBalance.setScale(2, RoundingMode.HALF_UP), required, leverage)
                ok
            }
            direction == TradeDirection.DEX_BUY -> {
                // SPOT: exige saldo físico do base token para vender/short na CEX
                val required = tradeSizeBase.add(minCexBaseReserve).setScale(8, RoundingMode.HALF_UP)
                val baseBalance = getBaseBalance(baseSymbol) ?: BigDecimal.ZERO
                val ok = baseBalance >= required
                if (!ok) log.warn("[CEX][SPOT] {} insuficiente — disp={} req={}",
                    baseSymbol, baseBalance.setScale(6, RoundingMode.HALF_UP), required)
                ok
            }
            else -> {
                // DEX_SELL: PERP usa margem (nocional / leverage); SPOT usa nocional total.
                val snap = snapshot() ?: return false
                val divisor = if (tradeType == CexTradeType.PERP) safeLeverage else BigDecimal.ONE
                val required = tradeSizeBase.multiply(cexAsk)
                    .multiply(bufferMultiplier)
                    .divide(divisor, 8, RoundingMode.HALF_UP)
                    .add(minCexQuoteReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val ok = snap.usdBalance >= required
                if (!ok) log.warn("[CEX][{}] USDT insuficiente — disp={} req={} lev={}x",
                    tradeType.name,
                    snap.usdBalance.setScale(2, RoundingMode.HALF_UP), required, leverage)
                ok
            }
        }
    }

    /**
     * Consulta o taker fee rate atual da conta no CEX.
     * @return taxa como BigDecimal (ex: 0.0075 para 0.75%), ou null em caso de erro.
     */
    fun fetchTakerFeeRate(): BigDecimal? = client.getTakerFeeRate()

    /**
     * Scheduled refresh every 300 s (5 min) fallback.
     * Updates cache and logs current balances if the Private WSS stream drops.
     */
    @Scheduled(fixedDelay = 300_000)
    fun updateCexMetrics() {
        refreshBalances()
        log.debug("[INVENTORY] Scheduled fallback REST executado — ETH={} USD={}", 
            _cachedEth.setScale(4, RoundingMode.HALF_UP),
            _cachedUsd.setScale(2, RoundingMode.HALF_UP))
    }
}
