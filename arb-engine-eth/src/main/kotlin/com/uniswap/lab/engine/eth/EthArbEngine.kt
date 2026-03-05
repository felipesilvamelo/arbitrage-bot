package com.uniswap.lab.engine.eth

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.HedgedExecutionService
import com.uniswap.lab.core.engine.InventorySnapshot
import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.monitor.CoinbasePriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicLong

/**
 * Orquestrador central do loop de arbitragem CEX/DEX (tick: 500 ms).
 *
 * Opera exclusivamente em modo **hedge delta-neutro**:
 *   - Detecta spread entre preço Coinbase (CEX) e pool Uniswap V4 (DEX).
 *   - Executa ambas as pernas simultaneamente via [HedgedExecutionService]:
 *       DEX_BUY  (cexPrice > dexPrice) → compra ETH no DEX + vende ETH na CEX
 *       DEX_SELL (dexPrice > cexPrice) → vende ETH no DEX + compra ETH na CEX
 *   - Portfólio permanece neutro: sem acúmulo direcional de ETH ou USDC.
 *
 * Responsabilidades:
 *   - Pré-filtros: inventário, spread mínimo, lucro mínimo
 *   - Guard de spread fresco antes de assinar a transação
 *   - Kill-switch de reverts consecutivos
 *
 * Delegações:
 *   - Preço DEX, execução on-chain, simulação → [ExecutionService]
 *   - Perna CEX + coordenação dual-leg → [HedgedExecutionService]
 *   - Saldos, floor dinâmico → [InventoryService]
 */
@Service
class EthArbEngine(
    private val inventory:        InventoryService,
    private val execution:        ExecutionService,
    private val hedgedExecution:  HedgedExecutionService,
    private val cexInventory:     CexInventoryService,
    private val priceFeed:        CoinbasePriceFeed,
    private val dexFeed:          UniswapDexPriceFeed,
    private val metrics:          ArbitrageMetrics,
    private val objectMapper:     ObjectMapper,
    @Value("\${arbitrage.max-consecutive-reverts:5}")
    private val maxReverts: Int,
    @Value("\${arbitrage.cooldown-minutes:5}")
    private val cooldownMinutes: Long,
    @Value("\${hedge.min-cex-usd-reserve:20.00}")
    private val minCexUsdReserve: BigDecimal = BigDecimal("20.00"),
    @Value("\${hedge.min-cex-eth-reserve:0.005}")
    private val minCexEthReserve: BigDecimal = BigDecimal("0.005"),
    @Value("\${coinbase.taker-fee-pct:0.0075}")
    private val cexTakerFeePct: BigDecimal = BigDecimal("0.0075"),
    @Value("\${arbitrage.eth-usdc.pool-fee:500}")
    private val ethUsdcPoolFee: Int = 500,
    @Value("\${arbitrage.eth-usdc.pool-tick-spacing:10}")
    private val ethUsdcTickSpacing: Int = 10,
    @Value("\${arbitrage.cooldown-between-trades-ms:3000}")
    private val cooldownBetweenTradesMs: Long = 3_000L,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double = 0.1,
    @Value("\${arbitrage.eth-usdc.enabled:true}")
    private val enabled: Boolean = true,
) {
    private val log = LoggerFactory.getLogger(EthArbEngine::class.java)

    // gas price em wei (lazy: avaliado após Spring injetar gasPriceGwei)
    private val GAS_PRICE: BigInteger by lazy {
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()
    }

    @Volatile private var startupComplete   = false
    @Volatile private var lastTradeTime     = 0L
    @Volatile private var lastSkipLogTime   = 0L
    @Volatile private var lastStatusLogTime = 0L
    @Volatile private var consecutiveReverts = 0
    @Volatile private var cooldownUntil     = 0L

    // ─── Throttle para avaliações event-driven ────────────────────────────────
    private val lastEvaluateMs = AtomicLong(0L)
    private val THROTTLE_MS    = 100L

    companion object {
        // Estimativa conservadora para cálculo de custo no dynamic floor.
        // GAS_LIMIT real de envio (2M) fica em ExecutionService.
        private val GAS_LIMIT   = BigInteger.valueOf(200_000L)
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        // ── Dimensionamento de trades ────────────────────────────────────────
        private val MIN_USDC_TO_BUY = BigDecimal("10.00")  // USDC mínimo para DEX_BUY

        // ── Reserva de ETH para gás ──────────────────────────────────────────
        // No modo hedge, ETH só é gasto em gás (não é tokenIn do DEX_SELL).
        // Abaixo deste piso o DEX_SELL é bloqueado para proteger a reserva de gás.
        private val GAS_RESERVE_ETH = BigDecimal("0.010")  // 0.01 ETH

        // ── Estimativa de impacto de preço para filtro de P&L ───────────────
        private val PRICE_IMPACT_EST_PCT = BigDecimal("0.0005")  // 0.05% (5 bps)

        // ── Throttles ────────────────────────────────────────────────────────
        private const val SKIP_LOG_INTERVAL_MS = 5_000L
        private const val STATUS_LOG_INTERVAL_MS = 600_000L
    }

    // ─── Inicialização ────────────────────────────────────────────────────────

    /**
     * Registra callbacks de atualização de preço nos feeds DEX e CEX.
     * Chamado automaticamente pelo Spring antes do ApplicationReadyEvent.
     */
    @PostConstruct
    fun init() {
        dexFeed.onPriceUpdate   = { _ -> throttledEvaluate() }
        priceFeed.onPriceUpdate = { _ -> throttledEvaluate() }
    }

    /**
     * Dispara [evaluate] respeitando o throttle de [THROTTLE_MS] ms.
     * Evita avaliações redundantes quando DEX e CEX emitem ticks simultâneos.
     */
    private fun throttledEvaluate() {
        val now = System.currentTimeMillis()
        if (now - lastEvaluateMs.get() < THROTTLE_MS) return
        lastEvaluateMs.set(now)
        evaluate()
    }

    // ─── Startup ──────────────────────────────────────────────────────────────

    @EventListener(ApplicationReadyEvent::class)
    fun performStartupRebalance() {
        val initSuccess = execution.initializeStartupRoutine()

        val strategySettings = inventory.getCurrentSettings()
        val profileId        = inventory.getCurrentProfileId().uppercase()
        val sizePct          = strategySettings.tradeSizeFactor.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP)
        val minProfit        = strategySettings.minNetProfitUsd.setScale(2, RoundingMode.HALF_UP)
        if (!enabled) {
            log.warn("[STRATEGY] ETH/USDC trading DESATIVADO (arbitrage.eth-usdc.enabled=false). " +
                "Engine inativo — altcoins não são afetados.")
            startupComplete = true  // permite que evaluate() passe ao guard !enabled sem ciclos desnecessários
            return
        }
        log.info(
            "[STRATEGY] Iniciando em modo HEDGE {} (Size: {}%, MinProfit: \${}, Slippage: {} bps)",
            profileId, sizePct.toPlainString(), minProfit.toPlainString(), strategySettings.slippageBps,
        )

        // ── Patrimônio inicial para delta tracking ────────────────────────────
        try {
            val eth  = inventory.getEthBalance()
            val usdc = inventory.getUsdcBalance()
            var price: BigDecimal? = null
            for (attempt in 1..5) {
                price = priceFeed.getLatestPrice()
                if (price != null) break
                Thread.sleep(1_000)
            }
            if (price != null && price > BigDecimal.ZERO) {
                val totalEth = eth.add(usdc.divide(price, 8, RoundingMode.HALF_UP))
                    .setScale(8, RoundingMode.HALF_UP)
                metrics.setInitialBalances(eth, usdc, totalEth)
                log.info(
                    "[DELTA] Patrimônio inicial DEX — {} ETH  ({} ETH + {} USDC @ {} USD/ETH)",
                    totalEth.toPlainString(),
                    eth.setScale(6, RoundingMode.HALF_UP),
                    usdc.setScale(2, RoundingMode.HALF_UP),
                    price.setScale(2, RoundingMode.HALF_UP),
                )

                // Captura saldos CEX iniciais para patrimônio consolidado no dashboard
                try {
                    val cexSnap = cexInventory.snapshot() ?: cexInventory.refreshBalances()
                    if (cexSnap != null) {
                        metrics.setInitialCexBalances(cexSnap.ethBalance, cexSnap.usdBalance)
                        log.info(
                            "[DELTA] Patrimônio inicial CEX — {} ETH  {} USDC",
                            cexSnap.ethBalance.setScale(6, RoundingMode.HALF_UP),
                            cexSnap.usdBalance.setScale(2, RoundingMode.HALF_UP),
                        )
                    }
                } catch (ex: Exception) {
                    log.warn("[DELTA] Falha ao capturar saldos CEX iniciais: {}", ex.message)
                }
            } else {
                log.warn("[DELTA] Preço CEX indisponível no startup — fallback via updatePortfolioMetrics em 60 s.")
            }
        } catch (ex: Exception) {
            log.warn("[DELTA] Falha ao capturar patrimônio inicial: {}", ex.message)
        }

        // ── Verificação de balanço de startup ─────────────────────────────────
        // O bot opera em modo hedge puro — rebalanceamento automático (DEX-only)
        // violaria o contrato delta-neutro. Se o portfólio estiver desequilibrado,
        // o operador deve rebalancear manualmente antes de iniciar o bot.
        try {
            val action = inventory.checkAndCalculateStartupRebalance()
            if (action.required) {
                val ethPct  = inventory.targetEthPct.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP)
                val usdcPct = BigDecimal.ONE.subtract(inventory.targetEthPct).multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP)
                log.warn(
                    "[STARTUP] ⚠️  Portfólio desequilibrado — alvo {}% ETH / {}% USDC não atingido. " +
                    "Ação necessária: {} {}. " +
                    "O bot iniciará normalmente, mas operará em apenas uma direção até o portfólio ser rebalanceado manualmente.",
                    ethPct, usdcPct,
                    if (action.tokenIn == "USDC") "comprar ETH com" else "vender ETH por",
                    "${action.amountIn.setScale(4, RoundingMode.HALF_UP)} ${action.tokenIn}",
                )
            }
        } catch (ex: Exception) {
            log.warn("[STARTUP] Falha ao verificar balanço inicial: {}", ex.message)
        }

        startupComplete = initSuccess
        inventory.updatePortfolioMetrics()
    }

    // ─── Main loop (event-driven + fallback 2 s) ─────────────────────────────

    /**
     * Avaliação de arbitragem — disparada por eventos de preço (DEX/CEX) ou pelo fallback.
     *
     * Fluxo:
     *   1. Lê saldos DEX + preço CEX; lê preço DEX do cache [UniswapDexPriceFeed]
     *   2. Calcula spread e direção
     *   3. Filtra: saldo mínimo DEX, dynamicFloor, lucro mínimo
     *   4. Verifica saldo CEX
     *   5. Guard de spread fresco via eth_call (pré-assinatura)
     *   6. Executa hedge dual-leg via [HedgedExecutionService]
     */
    @Scheduled(fixedDelay = 2000)
    fun fallbackEvaluate() = throttledEvaluate()

    @Synchronized
    fun evaluate() {
        if (!startupComplete) return
        if (!enabled) return

        val now = System.currentTimeMillis()
        if (now < cooldownUntil) {
            val remainingMs = cooldownUntil - now
            log.info("[IDLE] Em cooldown por {} min ({} ms).", remainingMs / 60_000, remainingMs)
            return
        }
        if (now - lastTradeTime < cooldownBetweenTradesMs) return

        // ── 1. Saldo ETH e preços ─────────────────────────────────────────────
        val ethBalance = execution.withRetry("getEthBalance") { inventory.getEthBalance() } ?: return
        val cexPrice   = priceFeed.getLatestPrice() ?: return
        val start      = System.currentTimeMillis()

        // Preço DEX lido do cache (zero eth_call no hot-path).
        // Se o feed estiver stale (>30 s sem swap), aguarda reconexão do WebSocket.
        if (dexFeed.isStale()) {
            log.debug("[DEX-FEED] Preço DEX desatualizado — ciclo pausado.")
            return
        }
        val dexPrice = dexFeed.latestPrice().takeIf { it > BigDecimal.ZERO } ?: return

        val spread    = cexPrice.subtract(dexPrice).abs().divide(cexPrice, 8, RoundingMode.HALF_UP)
        val direction = TradeDirection.from(cexPrice, dexPrice)
        val side      = direction.label

        val strategySettings = inventory.getCurrentSettings()

        // ── 2. Pré-filtro de inventário (perna DEX) ───────────────────────────
        val walletUsdc: BigDecimal
        val tradeSizeEth: BigDecimal
        when (direction) {
            TradeDirection.DEX_SELL -> {
                walletUsdc = BigDecimal.ZERO
                // DEX_SELL: ETH é tokenIn — reservar GAS_RESERVE_ETH para gás
                val usableEth = ethBalance.subtract(GAS_RESERVE_ETH).max(BigDecimal.ZERO)
                if (usableEth <= BigDecimal.ZERO) {
                    logStatusIfDue("GAS")
                    return
                }
                tradeSizeEth = usableEth.multiply(strategySettings.tradeSizeFactor).setScale(18, RoundingMode.DOWN)
            }
            TradeDirection.DEX_BUY -> {
                val usdcBal = execution.withRetry("getUsdcBalance") { inventory.getUsdcBalance() } ?: return
                if (usdcBal < MIN_USDC_TO_BUY) {
                    logStatusIfDue("ETH")
                    return
                }
                walletUsdc   = usdcBal
                tradeSizeEth = if (dexPrice > BigDecimal.ZERO)
                    walletUsdc.multiply(strategySettings.tradeSizeFactor).divide(dexPrice, 18, RoundingMode.DOWN)
                else BigDecimal.ZERO
            }
        }

        // ── 3. Snapshot pré-trade ─────────────────────────────────────────────
        val usdcForSnapshot  = if (direction == TradeDirection.DEX_BUY) walletUsdc
                               else try { inventory.getUsdcBalance() } catch (e: Exception) { BigDecimal.ZERO }
        val preTradeSnapshot: InventorySnapshot? = inventory.snapshot(ethBalance, usdcForSnapshot)

        // ── 4. Custos base ────────────────────────────────────────────────────
        val tradeSizeUsd = tradeSizeEth.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)
        val gasCostUsd   = BigDecimal(GAS_LIMIT.multiply(GAS_PRICE))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)
        val poolFeePct   = BigDecimal(ethUsdcPoolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd   = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val cexFeeUsd    = cexTakerFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        // ── 5. Filtro de spread (dynamicFloor puro) ───────────────────────────
        val dynamicFloor = inventory.calculateDynamicMinSpread(tradeSizeUsd, gasCostUsd, poolFeeUsd, cexFeeUsd)
        if (spread <= dynamicFloor) return

        // ── 6. Lucro esperado e filtro de mínimo ──────────────────────────────
        val profitUsd      = spread.multiply(cexPrice).multiply(tradeSizeEth).setScale(4, RoundingMode.HALF_UP)
        val priceImpactUsd = PRICE_IMPACT_EST_PCT.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val netProfitUsd   = profitUsd
            .subtract(poolFeeUsd).subtract(gasCostUsd).subtract(cexFeeUsd).subtract(priceImpactUsd)
            .setScale(4, RoundingMode.HALF_UP)
        if (netProfitUsd < strategySettings.minNetProfitUsd) {
            logSkipMargin(side, spread, profitUsd, poolFeeUsd.add(gasCostUsd).add(cexFeeUsd), netProfitUsd,
                priceImpactUsd, tradeSizeEth, ethBalance, walletUsdc, dexPrice, cexPrice)
            return
        }

        val latencyMs       = System.currentTimeMillis() - start
        val expectedMetrics = TradeMetrics(
            grossProfitUsd = profitUsd.toPlainString(),
            gasCostUsd     = gasCostUsd.toPlainString(),
            netProfitUsd   = netProfitUsd.toPlainString(),
            latencyMs      = latencyMs,
        )

        // ── 7. Verificação de saldo CEX ───────────────────────────────────────
        if (!checkCexBalance(direction, tradeSizeEth, cexPrice)) {
            log.warn("[HEDGE] CEX sem saldo suficiente — trade pulado.")
            return
        }

        // ── 8. Verificação de saldo DEX ───────────────────────────────────────
        if (!execution.checkTradeBalance(
                direction     = direction,
                amount        = tradeSizeEth,
                dexPrice      = dexPrice,
                ethBalance    = ethBalance,
                preloadedUsdc = if (direction == TradeDirection.DEX_BUY) walletUsdc else null,
            )
        ) return

        // ── 9. Guard de spread fresco (pré-assinatura) ────────────────────────
        val freshDexPrice = execution.withRetry("fetchDexPrice.guard") { execution.fetchDexPrice() }
        if (freshDexPrice == null) {
            log.warn("[GUARD] Re-validação cancelada — DEX price indisponível.")
            return
        }
        val freshSpread    = cexPrice.subtract(freshDexPrice).abs().divide(cexPrice, 8, RoundingMode.HALF_UP)
        val freshDirection = TradeDirection.from(cexPrice, freshDexPrice)
        if (freshDirection != direction || freshSpread <= dynamicFloor) {
            log.warn(
                "[GUARD] Spread expirou: eval={}% → fresh={}% (min={}%)  dexEval={} dexFresh={}",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                freshSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                dynamicFloor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                dexPrice.toPlainString(), freshDexPrice.toPlainString(),
            )
            return
        }

        // Todos os filtros passaram — registra avaliação e dispara execução.
        metrics.recordTrade(latencyMs)
        lastTradeTime = System.currentTimeMillis()

        log.info(objectMapper.writeValueAsString(TradeEvent(
            event   = "TRADE_DISPATCHING",
            stage   = "STRATEGY[HEDGE]",
            pair    = "ETH/USDC",
            side    = side,
            sizeBase = tradeSizeEth.setScale(6, RoundingMode.HALF_UP).toPlainString(),
            metrics = expectedMetrics,
            context = TradeContext(
                wallet            = "Bot",
                ethBalanceBefore  = ethBalance.toPlainString(),
                usdcBalanceBefore = walletUsdc.toPlainString(),
                usdcAllowance     = "N/A",
                dexPrice          = freshDexPrice.toPlainString(),
                poolFee           = ethUsdcPoolFee,
                poolTickSpacing   = ethUsdcTickSpacing,
            ),
        )))

        // ── 10. Execução hedge dual-leg ───────────────────────────────────────
        val hedgeResult = try {
            hedgedExecution.executeHedgedTrade(
                direction        = direction,
                amount           = tradeSizeEth,
                dexPrice         = freshDexPrice,
                cexPrice         = cexPrice,
                preTradeSnapshot = preTradeSnapshot,
                expectedMetrics  = expectedMetrics,
            )
        } catch (e: Exception) {
            log.error(objectMapper.writeValueAsString(TradeEvent(
                event   = "TRADE_REVERT",
                stage   = "HEDGE_DISPATCH",
                pair    = "ETH/USDC",
                side    = side,
                sizeBase = tradeSizeEth.toPlainString(),
                error   = TradeError(reason = e.message ?: "Unknown Error"),
            )))
            consecutiveReverts += 1
            checkKillSwitch()
            return
        }

        when {
            hedgeResult.success && !hedgeResult.splitFill -> {
                consecutiveReverts = 0
                log.info(
                    "[HEDGE] lockedSpread={}%  net=\${}  cexOrder={}",
                    hedgeResult.lockedSpreadPct,
                    hedgeResult.netProfitUsd,
                    hedgeResult.cexOrderId,
                )
            }
            hedgeResult.splitFill -> {
                log.warn("[HEDGE] Split fill — DEX confirmado, CEX não preenchido. cexOrder={}", hedgeResult.cexOrderId)
            }
            else -> {
                consecutiveReverts += 1
                checkKillSwitch()
            }
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Ativa cooldown global se o número de reverts consecutivos atingir [maxReverts].
     */
    private fun checkKillSwitch() {
        if (consecutiveReverts >= maxReverts) {
            cooldownUntil = System.currentTimeMillis() + cooldownMinutes * 60_000L
            log.warn(
                "[WARN] ❄️ COOLDOWN: {} falhas consecutivas. Pausando por {} minutos.",
                consecutiveReverts, cooldownMinutes,
            )
            consecutiveReverts = 0
        } else if (consecutiveReverts >= 3) {
            log.warn(
                "[KILL-SWITCH] {} falhas consecutivas — verifique slippage no application.yml.",
                consecutiveReverts,
            )
        }
    }

    /**
     * Verifica se a Coinbase tem saldo suficiente para a perna CEX do hedge.
     *
     * DEX_SELL + CEX BUY  → CEX precisa de USD ≥ tradeSize × cexPrice × 1.01 + [minCexUsdReserve]
     * DEX_BUY  + CEX SELL → CEX precisa de ETH ≥ tradeSize + [minCexEthReserve]
     */
    private fun checkCexBalance(direction: TradeDirection, tradeSizeEth: BigDecimal, cexPrice: BigDecimal): Boolean {
        val snap = cexInventory.snapshot() ?: run {
            cexInventory.refreshBalances() ?: return false
        }
        return when (direction) {
            TradeDirection.DEX_SELL -> {
                val required = tradeSizeEth.multiply(cexPrice)
                    .multiply(BigDecimal("1.01"))
                    .add(minCexUsdReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val ok = snap.usdBalance >= required
                if (!ok) log.warn(
                    "[HEDGE] Saldo CEX USD insuficiente — disp={} necessário={}",
                    snap.usdBalance.setScale(2, RoundingMode.HALF_UP), required,
                )
                ok
            }
            TradeDirection.DEX_BUY -> {
                val required = tradeSizeEth.add(minCexEthReserve).setScale(8, RoundingMode.HALF_UP)
                val ok = snap.ethBalance >= required
                if (!ok) log.warn(
                    "[HEDGE] Saldo CEX ETH insuficiente — disp={} necessário={}",
                    snap.ethBalance.setScale(6, RoundingMode.HALF_UP), required,
                )
                ok
            }
        }
    }

    /** Emite "[STATUS] Aguardando X para operar" no máximo 1× a cada 10 min. */
    private fun logStatusIfDue(assetHeld: String) {
        val now = System.currentTimeMillis()
        if (now - lastStatusLogTime < STATUS_LOG_INTERVAL_MS) return
        lastStatusLogTime = now
        log.info("[STATUS] Aguardando {} para operar", assetHeld)
    }

    /** Log throttleado de SKIP[MARGIN] — no máximo 1× a cada 5 s. */
    private fun logSkipMargin(
        side:           String,
        spread:         BigDecimal,
        profitUsd:      BigDecimal,
        totalCostUsd:   BigDecimal,
        netProfitUsd:   BigDecimal,
        priceImpactUsd: BigDecimal,
        tradeSizeEth:   BigDecimal,
        ethBalance:     BigDecimal,
        walletUsdc:     BigDecimal,
        dexPrice:       BigDecimal,
        cexPrice:       BigDecimal,
    ) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSkipLogTime < SKIP_LOG_INTERVAL_MS) return
        lastSkipLogTime = nowMs

        val spreadUsdPerEth = spread.multiply(cexPrice)
        val requiredSize    = if (spreadUsdPerEth > BigDecimal.ZERO)
            totalCostUsd.divide(spreadUsdPerEth, 6, RoundingMode.UP) else null
        val slipTag = if (netProfitUsd <= BigDecimal.ZERO) "  ⚠SLIP<0" else ""

        if (side == "SELL") {
            log.warn(
                "SKIP[MARGIN]  spread={}%  bruto=\${} ≤ custo=\${}{}  " +
                "│ impacto≈\${} líq=\${}  │ precisa={} ETH | disp={} ETH",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                profitUsd, totalCostUsd, slipTag,
                priceImpactUsd, netProfitUsd,
                requiredSize?.toPlainString() ?: "∞",
                tradeSizeEth.setScale(6, RoundingMode.HALF_UP),
            )
        } else {
            val requiredUsdc = requiredSize?.multiply(dexPrice)?.setScale(2, RoundingMode.HALF_UP)
            val dispUsdc     = walletUsdc
                .multiply(inventory.getCurrentSettings().tradeSizeFactor)
                .setScale(2, RoundingMode.HALF_UP)
            log.warn(
                "SKIP[MARGIN]  spread={}%  bruto=\${} ≤ custo=\${}{}  " +
                "│ impacto≈\${} líq=\${}  │ precisa={} USDC | disp={} USDC",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                profitUsd, totalCostUsd, slipTag,
                priceImpactUsd, netProfitUsd,
                requiredUsdc?.toPlainString() ?: "∞",
                dispUsdc,
            )
        }
    }
}
