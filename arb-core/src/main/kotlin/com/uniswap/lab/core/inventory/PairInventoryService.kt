package com.uniswap.lab.core.inventory

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.execution.InventorySnapshot
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Serviço de inventário para um par específico (LINK/USDC, cbETH/USDC, ETH/USDC, etc.).
 *
 * Responsabilidades:
 *  - Leitura de saldos do base token e do USDC via RPC
 *  - Cache atômico de saldos (lido pelo ArbEngine sem RPC no hot-path)
 *  - Cálculo do dynamic floor (spread mínimo para garantir lucro)
 *
 * Instanciado pelo [com.uniswap.lab.app.config.PairEngineConfig] — um por par ativo.
 * NÃO é um @Service Spring; gerenciado manualmente pelo factory.
 *
 * Thread-safety:
 *  - Saldo base: @Volatile (leitura única, atualizada pelo engine do par)
 *  - Saldo USDC: compartilhado via [SharedUsdcReserve] para evitar race condition
 *    entre engines que competem pelo mesmo USDC
 */
class PairInventoryService(
    val pair:              PairConfig,
    private val wallet:    WalletManager,
    private val priceFeed: PriceFeed,
    private val defaults: ArbitrageDefaults,
    private val sharedUsdc: SharedUsdcReserve,
) {
    private val log = LoggerFactory.getLogger("PairInventory[${pair.id}]")

    /** Cache atômico do saldo base (ex: LINK, cbETH) em unidades humanas. */
    @Volatile private var _cachedBase: BigDecimal = BigDecimal.ZERO
    val cachedBaseBalance: BigDecimal get() = _cachedBase

    companion object {
        /** Spread mínimo absoluto — fallback quando tradeSizeUsd ≤ 0. */
        val MIN_SPREAD_PCT: BigDecimal = BigDecimal("0.0015")  // 0.15%
        private val WEI_PER_ETH = BigDecimal("1e18")
        // 120s: o WalletStateFeed escopado à wallet invalida o cache em tempo
        // real via onMessage, portanto o TTL maior não gera staleness perceptível
        // e corta chamadas eth_getBalance em 75% no hot-path.
        private const val ETH_BALANCE_TTL_MS = 120_000L
    }

    /** Cache do saldo ETH com TTL — evita abort por timeout RPC no hot-path. */
    @Volatile private var _cachedEthBalance: BigDecimal? = null
    @Volatile private var _ethBalanceFetchedAt: Long = 0L

    // ─── Balance reads ────────────────────────────────────────────────────────

    /**
     * Lê saldo atual de ETH nativo via RPC (necessário para verificação de gás).
     * Válido para qualquer par — gás é sempre ETH na Base.
     *
     * Usa cache com TTL de 30s: se a chamada RPC falhar mas existir um valor recente
     * em cache, retorna o cache (com warn) em vez de lançar exceção e abortar o evaluate().
     * Lança exceção apenas se não houver nenhum valor em cache — situação inicial antes
     * do primeiro fetch bem-sucedido.
     */
    fun getEthBalance(): BigDecimal {
        val now = System.currentTimeMillis()
        if (now - _ethBalanceFetchedAt < ETH_BALANCE_TTL_MS) {
            _cachedEthBalance?.let { return it }
        }
        return try {
            val raw = wallet.getEthBalanceRaw(wallet.walletAddress)
            val balance = BigDecimal(raw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            _cachedEthBalance = balance
            _ethBalanceFetchedAt = now
            balance
        } catch (e: Exception) {
            val cached = _cachedEthBalance
            if (cached != null) {
                log.warn("[{}] Falha ao ler saldo ETH (usando cache): {}", pair.id, e.message)
                cached
            } else {
                throw e  // sem cache — propaga para BaseArbEngine abortar o evaluate()
            }
        }
    }

    /** Saldo atual de USDC do pool compartilhado (leitura sem RPC). */
    fun currentUsdcBalance(): BigDecimal = sharedUsdc.currentBalance()

    /**
     * Lê saldo atual do base token via RPC.
     * Para ETH nativo (baseIsNativeEth=true), desconta a reserva de gás.
     */
    fun getBaseBalance(): BigDecimal {
        return if (pair.baseIsNativeEth) {
            val raw = wallet.getEthBalanceRaw(wallet.walletAddress)
            val eth = BigDecimal(raw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            (eth - pair.gasReserveEth).max(BigDecimal.ZERO)
        } else {
            val raw = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
            BigDecimal(raw).divide(
                BigDecimal.TEN.pow(pair.baseToken.decimals),
                pair.baseToken.decimals, RoundingMode.HALF_UP
            )
        }
    }

    /**
     * Lê saldo atual do USDC via RPC.
     * Delegado ao [SharedUsdcReserve] para sincronização entre engines.
     */
    fun getQuoteBalance(): BigDecimal = sharedUsdc.fetchFreshBalance(wallet)

    /**
     * Atualiza os caches de base token e USDC após cada trade ou no scheduler 60s.
     */
    fun refreshBalances(): InventorySnapshot? {
        return try {
            val base  = getBaseBalance()
            val usdc  = getQuoteBalance()
            val price = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)

            _cachedBase = base
            sharedUsdc.update(usdc)

            log.debug("[REFRESH] {} base={}  USDC={}", pair.id,
                base.setScale(6, RoundingMode.HALF_UP),
                usdc.setScale(2, RoundingMode.HALF_UP))

            InventorySnapshot(
                baseBalance = base,
                usdcBalance = usdc,
                cexPrice    = price ?: BigDecimal.ZERO,
            )
        } catch (ex: Exception) {
            log.warn("[REFRESH] Falha ao atualizar saldos (cache preservado): {}", ex.message)
            null
        }
    }

    // ─── USDC reservation (anti race-condition) ───────────────────────────────

    /**
     * Tenta reservar atomicamente [amount] USDC do pool compartilhado.
     */
    fun reserveUsdc(amount: BigDecimal): Boolean = sharedUsdc.reserve(amount)

    /**
     * Libera [amount] USDC de volta ao pool compartilhado.
     */
    fun releaseUsdc(amount: BigDecimal) = sharedUsdc.release(amount)

    // ─── Dynamic floor ────────────────────────────────────────────────────────

    /**
     * Spread mínimo dinâmico que garante lucro real por trade.
     *
     *   dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + fundingCostUsd + minNetProfitUsd) / tradeSizeUsd
     *
     * [fundingCostUsd] é não-zero apenas em trades PERP com funding adverso abaixo do threshold
     * (i.e., o bot monitora o custo mas ainda aceita o trade com floor elevado).
     *
     * @return [MIN_SPREAD_PCT] como fallback se tradeSizeUsd ≤ 0
     */
    fun calculateDynamicMinSpread(
        tradeSizeUsd:         BigDecimal,
        gasCostUsd:           BigDecimal,
        poolFeeUsd:           BigDecimal,
        cexFeeUsd:            BigDecimal = BigDecimal.ZERO,
        minNetProfitOverride: BigDecimal? = null,
        fundingCostUsd:       BigDecimal = BigDecimal.ZERO,
    ): BigDecimal {
        if (tradeSizeUsd <= BigDecimal.ZERO) return MIN_SPREAD_PCT
        val minProfit = minNetProfitOverride ?: defaults.minNetProfitUsd
        return gasCostUsd.add(poolFeeUsd).add(cexFeeUsd).add(fundingCostUsd).add(minProfit)
            .divide(tradeSizeUsd, 8, RoundingMode.CEILING)
    }

    fun getDefaults() = defaults

    /**
     * Retorna o tamanho máximo de trade que não causa mais que [maxSlippageBps]
     * de slippage dado o book atual da CEX.
     */
    fun computeMaxTradeSizeForSlippage(
        bookDepth: OrderBookDepth,
        direction: TradeDirection,
        maxSlippageBps: Int = 10,
    ): BigDecimal {
        val levels = when (direction) {
            TradeDirection.DEX_SELL -> bookDepth.asks
            TradeDirection.DEX_BUY  -> bookDepth.bids
        }

        if (levels.isEmpty()) return BigDecimal.ZERO

        val topPrice = levels.first().price
        val maxDeviation = BigDecimal(maxSlippageBps)
            .divide(BigDecimal("10000"), 8, RoundingMode.CEILING)

        val priceLimit = when (direction) {
            TradeDirection.DEX_SELL ->
                topPrice.multiply(BigDecimal.ONE.add(maxDeviation))
            TradeDirection.DEX_BUY  ->
                topPrice.multiply(BigDecimal.ONE.subtract(maxDeviation))
        }

        return levels
            .takeWhile { level ->
                when (direction) {
                    TradeDirection.DEX_SELL -> level.price <= priceLimit
                    TradeDirection.DEX_BUY  -> level.price >= priceLimit
                }
            }
            .fold(BigDecimal.ZERO) { acc, level -> acc.add(level.quantity) }
    }
}
