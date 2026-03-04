package com.uniswap.lab.core.engine

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Snapshot imutável do inventário da carteira em um instante de tempo.
 *
 * Passado ao [ExecutionService] para que o Delta Real pós-trade seja calculado
 * sem chamadas RPC adicionais no hot-path.
 */
data class InventorySnapshot(
    val ethBalance:  BigDecimal,
    val usdcBalance: BigDecimal,
    val cexPrice:    BigDecimal,
) {
    /** Patrimônio total normalizado em ETH = ETH + USDC / cexPrice. */
    val totalEth: BigDecimal by lazy {
        if (cexPrice > BigDecimal.ZERO)
            ethBalance.add(usdcBalance.divide(cexPrice, 8, RoundingMode.HALF_UP))
                .setScale(8, RoundingMode.HALF_UP)
        else ethBalance
    }
}

/**
 * "Cérebro" financeiro do bot — responsabilidade única: inventário.
 *
 * Responsável por:
 *  - Leitura de saldos ETH e USDC via RPC
 *  - Manutenção de [lastKnownEthPct] (peso ETH no portfólio)
 *  - Cálculo do Dynamic Floor ([calculateDynamicMinSpread])
 *  - Atualização periódica das métricas de portfólio (60 s)
 */
data class RebalanceAction(
    val tokenIn: String,
    val tokenOut: String,
    val amountIn: BigDecimal,
    val required: Boolean
)

@Service
class InventoryService(
    private val wallet:        WalletManager,
    private val priceFeed:     PriceFeed,
    private val metrics:       ArbitrageMetrics,
    private val profileConfig: ArbitrageProfileConfig,
    @Value("\${arbitrage.inventory.rebalance.target-eth-pct:0.50}")
    val targetEthPct: BigDecimal,
    @Value("\${arbitrage.inventory.rebalance.threshold-pct:0.15}")
    val rebalanceThresholdPct: BigDecimal,
) {
    private val log = LoggerFactory.getLogger(InventoryService::class.java)

    /**
     * Peso ETH no portfólio total — atualizado a cada 60 s por [updatePortfolioMetrics].
     * Alimenta o Dynamic Inventory Bias no [EthArbEngine] sem custo de RPC no hot-path.
     * Inicializado em 0.50 (50/50) até o primeiro ciclo de atualização.
     */
    @Volatile
    private var _lastKnownEthPct: BigDecimal = BigDecimal("0.50")
    val lastKnownEthPct: BigDecimal get() = _lastKnownEthPct

    /**
     * Cache atômico de saldos — populado por [refreshBalances] e [updatePortfolioMetrics].
     *
     * O [com.uniswap.lab.core.dashboard.DashboardTUI] lê exclusivamente destas referências,
     * garantindo que CEX price + ETH + USDC venham sempre do mesmo snapshot RPC.
     * Inicializados em ZERO; o dashboard mostra "--" até o primeiro refresh.
     */
    @Volatile private var _cachedEth:  BigDecimal = BigDecimal.ZERO
    @Volatile private var _cachedUsdc: BigDecimal = BigDecimal.ZERO
    val cachedEthBalance:  BigDecimal get() = _cachedEth
    val cachedUsdcBalance: BigDecimal get() = _cachedUsdc

    companion object {
        internal const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
        private val WEI_PER_ETH         = BigDecimal("1e18")
        private val USDC_DIVISOR        = BigDecimal("1000000")           // 10^6
        private val HUNDRED             = BigDecimal("100")

        /** Spread mínimo padrão — fallback quando tradeSizeUsd ≤ 0. */
        val MIN_SPREAD_PCT = BigDecimal("0.0015")  // 0.15%

        // ── Limiar de desequilíbrio ──────────────────────────────────────────────
        private val USDC_IMBALANCE_THRESHOLD = BigDecimal("0.90")  // avisa se USDC > 90%
    }

    // ─── Balance reads ────────────────────────────────────────────────────────

    /**
     * Calcula o desequilíbrio do portfólio no startup — chamado uma única vez pelo
     * [com.uniswap.lab.engine.eth.EthArbEngine.performStartupRebalance].
     *
     * Retorna [RebalanceAction.required]=true se o desvio de [targetEthPct] superar
     * [rebalanceThresholdPct]. O bot não executa o rebalanceamento automaticamente
     * (violaria o contrato delta-neutro) — apenas notifica o operador via log.
     */
    fun checkAndCalculateStartupRebalance(): RebalanceAction {
        val ethBal  = getEthBalance()
        val usdcBal = getUsdcBalance()
        val price   = priceFeed.getLatestPrice() ?: return RebalanceAction("", "", BigDecimal.ZERO, false)
        if (price <= BigDecimal.ZERO) return RebalanceAction("", "", BigDecimal.ZERO, false)

        val ethValueUsd = ethBal.multiply(price)
        val totalUsd    = usdcBal.add(ethValueUsd)
        if (totalUsd <= BigDecimal.ZERO) return RebalanceAction("", "", BigDecimal.ZERO, false)

        val currentEthPct = ethValueUsd.divide(totalUsd, 4, RoundingMode.HALF_UP)
        val diff          = currentEthPct.subtract(targetEthPct)

        if (diff.abs() > rebalanceThresholdPct) {
            val targetEthUsd  = totalUsd.multiply(targetEthPct)
            val currentEthUsd = ethValueUsd

            return if (currentEthUsd < targetEthUsd) {
                val usdcToSell = targetEthUsd.subtract(currentEthUsd)
                RebalanceAction(
                    tokenIn  = "USDC",
                    tokenOut = "ETH",
                    amountIn = usdcToSell.min(usdcBal).setScale(6, RoundingMode.HALF_UP),
                    required = true,
                )
            } else {
                val ethToSell = currentEthUsd.subtract(targetEthUsd).divide(price, 18, RoundingMode.HALF_UP)
                RebalanceAction(
                    tokenIn  = "ETH",
                    tokenOut = "USDC",
                    amountIn = ethToSell.min(ethBal).setScale(18, RoundingMode.DOWN),
                    required = true,
                )
            }
        }

        return RebalanceAction("", "", BigDecimal.ZERO, false)
    }

    fun getEthBalance(): BigDecimal {
        val wei = wallet.getEthBalanceRaw(wallet.walletAddress)
        return BigDecimal(wei).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
    }

    fun getUsdcBalance(): BigDecimal {
        val raw = wallet.getErc20BalanceRaw(USDC_ADDRESS, wallet.walletAddress)
        return BigDecimal(raw).divide(USDC_DIVISOR, 6, RoundingMode.HALF_UP)
    }

    /**
     * Captura um [InventorySnapshot] a partir de valores **já lidos** pelo caller.
     * Retorna null se o feed CEX não estiver disponível.
     *
     * Usado pelo [EthArbEngine] para construir o snapshot pré-trade sem
     * chamadas RPC adicionais no [ExecutionService].
     */
    fun snapshot(ethBalance: BigDecimal, usdcBalance: BigDecimal): InventorySnapshot? {
        val price = priceFeed.getLatestPrice() ?: return null
        return InventorySnapshot(
            ethBalance  = ethBalance,
            usdcBalance = usdcBalance,
            cexPrice    = price,
        )
    }

    /**
     * Força a leitura síncrona de ambos os saldos via RPC e atualiza o cache atômico.
     *
     * Deve ser chamado ANTES de [com.uniswap.lab.core.dashboard.DashboardTUI.render] para
     * garantir que o dashboard exiba valores do mesmo ponto no tempo, eliminando o
     * bug de "Patrimônio Atual -19%" causado por leituras desincronizadas.
     *
     * @return [InventorySnapshot] com os valores recém-lidos, ou null em caso de falha
     *         (o cache mantém os últimos valores válidos).
     */
    fun refreshBalances(): InventorySnapshot? {
        return try {
            val eth   = getEthBalance()
            val usdc  = getUsdcBalance()
            val price = priceFeed.getLatestPrice() ?: run {
                // Mesmo sem preço CEX, atualiza os saldos no cache
                _cachedEth  = eth
                _cachedUsdc = usdc
                return null
            }
            // Atualização atômica: ambos os saldos do mesmo ciclo RPC
            _cachedEth  = eth
            _cachedUsdc = usdc

            // Atualiza lastKnownEthPct imediatamente após cada trade —
            // elimina o lag de até 60 s do scheduler updatePortfolioMetrics(),
            // permitindo que o bias orgânico reaja no ciclo seguinte (500 ms).
            val ethValueNow   = eth.multiply(price).setScale(2, RoundingMode.HALF_UP)
            val totalValueNow = usdc.add(ethValueNow)
            if (totalValueNow > BigDecimal.ZERO) {
                _lastKnownEthPct = ethValueNow.divide(totalValueNow, 4, RoundingMode.HALF_UP)
            }

            log.debug(
                "[REFRESH] Saldos atualizados — ETH={} USDC={} preço={} ethPct={}%",
                eth.setScale(6, RoundingMode.HALF_UP),
                usdc.setScale(2, RoundingMode.HALF_UP),
                price.setScale(2, RoundingMode.HALF_UP),
                _lastKnownEthPct.multiply(HUNDRED).setScale(1, RoundingMode.HALF_UP),
            )
            InventorySnapshot(ethBalance = eth, usdcBalance = usdc, cexPrice = price)
        } catch (ex: Exception) {
            log.warn("[REFRESH] Falha ao atualizar saldos (cache preservado): {}", ex.message)
            null
        }
    }

    // ─── Dynamic Floor ────────────────────────────────────────────────────────

    /**
     * Spread mínimo dinâmico que garante lucratividade real em cada trade.
     *
     *   dynamicFloor = (gasCostUsd + poolFeeUsd + MIN_NET_PROFIT_USD) / tradeSizeUsd
     *
     * Garante que, independente do tamanho do saldo ou preço do gás, a arbitragem
     * resulte em pelo menos $[MIN_NET_PROFIT_USD] líquidos.
     * Retorna [MIN_SPREAD_PCT] como fallback se [tradeSizeUsd] ≤ 0.
     */
    fun calculateDynamicMinSpread(
        tradeSizeUsd: BigDecimal,
        gasCostUsd:   BigDecimal,
        poolFeeUsd:   BigDecimal,
        cexFeeUsd:    BigDecimal = BigDecimal.ZERO,
    ): BigDecimal {
        if (tradeSizeUsd <= BigDecimal.ZERO) return MIN_SPREAD_PCT
        val settings = getCurrentSettings()
        return gasCostUsd.add(poolFeeUsd).add(cexFeeUsd).add(settings.minNetProfitUsd)
            .divide(tradeSizeUsd, 8, RoundingMode.CEILING)
    }

    // ─── Strategy profile helpers ──────────────────────────────────────────────

    fun getCurrentSettings(): ArbitrageProfileConfig.ProfileSettings =
        profileConfig.current()

    fun getCurrentProfileId(): String =
        profileConfig.profile

    // ─── Portfolio metrics (60 s) ─────────────────────────────────────────────

    /**
     * Atualiza métricas de portfólio a cada 60 s.
     *
     * Responsabilidades:
     *  1. Atualiza [lastKnownEthPct] → alimenta o Dynamic Inventory Bias.
     *  2. Captura patrimônio inicial (fallback) se o startup falhou.
     *  3. Loga aviso quando USDC > 90% do portfólio.
     */
    @Scheduled(fixedDelay = 60_000)
    fun updatePortfolioMetrics() {
        val ethBalance  = try { getEthBalance()  } catch (ex: Exception) { return }
        val usdcBalance = try { getUsdcBalance() } catch (ex: Exception) { return }
        val cexPrice    = priceFeed.getLatestPrice() ?: return

        val ethValue   = ethBalance.multiply(cexPrice).setScale(2, RoundingMode.HALF_UP)
        val totalValue = usdcBalance.add(ethValue)
        if (totalValue <= BigDecimal.ZERO) return

        // ── Fallback: captura patrimônio inicial se onApplicationReady falhou ──
        if (metrics.initialEthBalance.get() == null) {
            val totalEth = ethBalance.add(usdcBalance.divide(cexPrice, 8, RoundingMode.HALF_UP))
                .setScale(8, RoundingMode.HALF_UP)
            metrics.setInitialBalances(ethBalance, usdcBalance, totalEth)
            log.info("[DELTA] Patrimônio inicial capturado (fallback 60 s) — {} ETH", totalEth.toPlainString())
        }

        // Mantém o cache warm entre trades (o Dashboard lê daqui no próximo render)
        _cachedEth  = ethBalance
        _cachedUsdc = usdcBalance

        val usdcPct = usdcBalance.divide(totalValue, 4, RoundingMode.HALF_UP)
        _lastKnownEthPct = BigDecimal.ONE.subtract(usdcPct)

        if (usdcPct > USDC_IMBALANCE_THRESHOLD) {
            log.warn(
                "[PORTFOLIO] USDC representa {}% do capital total " +
                "({} USDC + {} ETH ≈ \${} USD) — considere rebalancear manualmente.",
                usdcPct.multiply(HUNDRED).setScale(1, RoundingMode.HALF_UP),
                usdcBalance.setScale(2, RoundingMode.HALF_UP),
                ethBalance.setScale(4, RoundingMode.HALF_UP),
                totalValue,
            )
        }
    }
}
