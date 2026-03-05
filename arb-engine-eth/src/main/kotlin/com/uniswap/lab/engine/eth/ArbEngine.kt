package com.uniswap.lab.engine.eth

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.HedgedExecutionService
import com.uniswap.lab.core.engine.PairInventoryService
import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramService
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.monitor.CoinbasePriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Engine de arbitragem hedge delta-neutro para qualquer par ERC-20/USDC.
 *
 * Complementa o [EthArbEngine] (par ETH/USDC) adicionando suporte a pares como
 * LINK/USDC e cbETH/USDC. Usa [PairConfig] para parametrizar todos os aspectos
 * específicos do par — tokens, pool V4, produto CEX e limites operacionais.
 *
 * NÃO é um @Service Spring — instanciado programaticamente pelo
 * [com.uniswap.lab.app.config.PairEngineConfig] a partir do YAML.
 * O ciclo de scheduling é gerenciado pelo mesmo PairEngineConfig.
 *
 * Fluxo de avaliação (espelho do [EthArbEngine.evaluate]):
 *   1. Lê preços CEX (WebSocket) e DEX (RPC)
 *   2. Calcula spread e direção do hedge
 *   3. Filtros: saldo mínimo, dynamicFloor, lucro mínimo
 *   4. Verifica saldo CEX
 *   5. Reserva USDC atomicamente (apenas DEX_BUY — anti race-condition)
 *   6. Guard de spread fresco (pré-assinatura)
 *   7. Executa hedge dual-leg via [HedgedExecutionService.executePairHedgedTrade]
 *
 * Delegações:
 *  - Preço DEX         → [ExecutionService.fetchDexPrice]
 *  - Hedge dual-leg    → [HedgedExecutionService.executePairHedgedTrade]
 *  - Saldos + floor    → [PairInventoryService]
 *  - Kill-switch/state → estado interno isolado por instância (por par)
 */
class ArbEngine(
    val pair:                    PairConfig,
    private val execution:       ExecutionService,
    private val hedged:          HedgedExecutionService,
    private val pairInventory:   PairInventoryService,
    private val cexInventory:    CexInventoryService,
    private val priceFeed:       CoinbasePriceFeed,
    private val dexFeed:         UniswapDexPriceFeed,
    private val metrics:         ArbitrageMetrics,
    private val telegram:        TelegramService,
    private val objectMapper:    ObjectMapper,
    private val maxReverts:              Int        = 5,
    private val cooldownMin:             Long       = 5L,
    private val cexTakerFeePct:         BigDecimal = BigDecimal("0.006"),
    private val cooldownBetweenTradesMs: Long       = 3_000L,
    private val gasPriceGwei:           Double     = 0.1,
) {
    private val log = LoggerFactory.getLogger("ArbEngine[${pair.id}]")

    /** Estado isolado por par — cada engine tem seu próprio kill-switch e cooldown. */
    @Volatile private var lastTradeTime          = 0L
    @Volatile private var lastSkipLogTime        = 0L
    @Volatile private var lastStatusLogTime      = 0L
    @Volatile private var consecutiveReverts     = 0
    @Volatile private var cooldownUntil          = 0L
    @Volatile private var lastCexBaseRefreshMs   = 0L

    /** Cache de liquidez in-range — atualizado a cada [LIQUIDITY_TTL_MS] ms via RPC. */
    @Volatile private var cachedLiquidity:      BigInteger? = null
    @Volatile private var liquidityFetchedAtMs: Long        = 0L

    // gas price em wei derivada do parâmetro configurável gasPriceGwei
    private val gasPrice: BigInteger =
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()

    companion object {
        private val GAS_LIMIT   = BigInteger.valueOf(200_000L)        // estimativa conservadora p/ custo
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        private const val SKIP_LOG_INTERVAL_MS   = 5_000L
        private const val STATUS_LOG_INTERVAL_MS = 600_000L

        /** Intervalo de refresh da liquidez in-range (não precisa ser por tick — muda lentamente). */
        private const val LIQUIDITY_TTL_MS = 30_000L
    }

    /**
     * Avalia e potencialmente executa um trade hedge para [pair].
     *
     * Chamado pelo scheduler do [com.uniswap.lab.app.config.PairEngineConfig]
     * no intervalo configurado por [PairConfig.tickIntervalMs].
     */
    fun evaluate() {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return
        if (now - lastTradeTime < cooldownBetweenTradesMs) return

        // ── 1. Preços CEX (WebSocket) e DEX (WebSocket cache → fallback RPC) ─
        val cexPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId) ?: return
        val start    = System.currentTimeMillis()
        // Hot-path: cache do WebSocket (zero eth_call); fallback RPC para pools de baixa atividade
        val dexPrice = dexFeed.latestPriceFor(pair)
            ?: execution.withRetry("fetchDexPrice[${pair.id}]") { execution.fetchDexPrice(pair) }
            ?: return

        val spread    = cexPrice.subtract(dexPrice).abs().divide(cexPrice, 8, RoundingMode.HALF_UP)
        val direction = TradeDirection.from(cexPrice, dexPrice)
        val side      = direction.label
        val settings  = pairInventory.getCurrentSettings()

        // Refresh liquidez in-range se o cache expirou (30 s) — não bloqueia se falhar
        refreshLiquidityIfStale()

        // ── 2. Saldo ETH (para gás) e saldo do par ───────────────────────────
        val ethBalance = try { pairInventory.getEthBalance() }
            catch (e: Exception) { log.warn("[{}] Falha ao ler saldo ETH: {}", pair.id, e.message); return }

        val baseBalance: BigDecimal
        val usdcBalance: BigDecimal

        when (direction) {
            TradeDirection.DEX_SELL -> {
                // Vende base token: verifica saldo do base token
                baseBalance = try { pairInventory.getBaseBalance() }
                    catch (e: Exception) { return }
                usdcBalance = BigDecimal.ZERO  // não necessário para pré-filtro DEX_SELL

                val usable = baseBalance.subtract(pair.gasReserveEth).max(BigDecimal.ZERO)
                if (usable <= BigDecimal.ZERO) {
                    logStatusIfDue("${pair.baseToken.symbol}")
                    return
                }
            }
            TradeDirection.DEX_BUY -> {
                // Compra base token com USDC: verifica saldo USDC
                usdcBalance = pairInventory.currentUsdcBalance()
                if (usdcBalance < pair.minQuoteToBuy) {
                    logStatusIfDue("USDC (min: ${pair.minQuoteToBuy.toPlainString()})")
                    return
                }
                baseBalance = BigDecimal.ZERO  // não necessário para pré-filtro DEX_BUY
            }
        }

        // ── 3. Tamanho do trade e custos ──────────────────────────────────────
        // fixedTradeUsd != null → tamanho fixo em USD; null → tradeSizeFactor × saldo.
        val fixedTradeUsd = pair.tradeSizeUsd  // val local necessária para smart cast entre módulos
        val tradeSizeBase: BigDecimal = when (direction) {
            TradeDirection.DEX_SELL -> {
                val usable = baseBalance.subtract(pair.gasReserveEth).max(BigDecimal.ZERO)
                if (fixedTradeUsd != null)
                    // Converte USD fixo → unidades do token base; nunca excede saldo usável.
                    fixedTradeUsd.divide(cexPrice, pair.baseToken.decimals, RoundingMode.DOWN)
                        .min(usable)
                else
                    usable.multiply(settings.tradeSizeFactor)
                        .setScale(pair.baseToken.decimals, RoundingMode.DOWN)
            }
            TradeDirection.DEX_BUY -> {
                val usableUsdc = if (fixedTradeUsd != null)
                    fixedTradeUsd.min(usdcBalance)  // USD fixo, limitado ao saldo disponível
                else
                    usdcBalance.multiply(settings.tradeSizeFactor)
                if (dexPrice > BigDecimal.ZERO)
                    usableUsdc.divide(dexPrice, pair.baseToken.decimals, RoundingMode.DOWN)
                else return
            }
        }
        if (tradeSizeBase <= BigDecimal.ZERO) return

        // DEX_BUY: usa dexPrice (USDC realmente gasto no DEX = fixedTradeUsd exato)
        // DEX_SELL: usa cexPrice (base token vendido → USD = fixedTradeUsd exato)
        val tradeSizeUsd = when (direction) {
            TradeDirection.DEX_BUY  -> tradeSizeBase.multiply(dexPrice)
            TradeDirection.DEX_SELL -> tradeSizeBase.multiply(cexPrice)
        }.setScale(4, RoundingMode.HALF_UP)
        val gasCostUsd   = BigDecimal(GAS_LIMIT.multiply(gasPrice))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)

        // Fee da pool: pair.poolFee em bps (ex: 3000 = 30 bps = 0.3%)
        val poolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        val cexFeeUsd = cexTakerFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        // ── 4. Filtro de spread (dynamic floor) ──────────────────────────────
        val minNetProfit = pair.minNetProfitUsd ?: settings.minNetProfitUsd
        val dynamicFloor = pairInventory.calculateDynamicMinSpread(
            tradeSizeUsd, gasCostUsd, poolFeeUsd, cexFeeUsd, pair.minNetProfitUsd)
        if (spread <= dynamicFloor) return

        // ── 5. Filtro de lucro esperado ───────────────────────────────────────
        val profitUsd      = spread.multiply(cexPrice).multiply(tradeSizeBase).setScale(4, RoundingMode.HALF_UP)
        val priceImpactUsd = computePriceImpact(tradeSizeUsd, dexPrice, direction)
            .multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val netProfitUsd   = profitUsd
            .subtract(poolFeeUsd).subtract(gasCostUsd).subtract(cexFeeUsd).subtract(priceImpactUsd)
            .setScale(4, RoundingMode.HALF_UP)

        if (netProfitUsd < minNetProfit) {
            logSkipMargin(side, spread, profitUsd, poolFeeUsd.add(gasCostUsd).add(cexFeeUsd),
                netProfitUsd, priceImpactUsd, tradeSizeBase, cexPrice)
            return
        }

        val latencyMs       = System.currentTimeMillis() - start
        val expectedMetrics = TradeMetrics(
            grossProfitUsd = profitUsd.toPlainString(),
            gasCostUsd     = gasCostUsd.toPlainString(),
            netProfitUsd   = netProfitUsd.toPlainString(),
            latencyMs      = latencyMs,
        )

        // ── 6. Verificação de saldo CEX ───────────────────────────────────────
        if (!checkCexBalance(direction, tradeSizeBase, cexPrice)) {
            log.warn("[{}] CEX sem saldo suficiente — trade pulado.", pair.id)
            return
        }

        // ── 7. Verificação de saldo DEX ───────────────────────────────────────
        if (!execution.checkPairTradeBalance(
                pair          = pair,
                direction     = direction,
                amount        = tradeSizeBase,
                dexPrice      = dexPrice,
                ethBalance    = ethBalance,
                preloadedBase = if (direction == TradeDirection.DEX_SELL) baseBalance else null,
                preloadedQuote = if (direction == TradeDirection.DEX_BUY) usdcBalance else null,
            )
        ) return

        // ── 8. Reserva atômica de USDC (apenas DEX_BUY) ──────────────────────
        // Protege contra race-condition quando dois engines competem pelo mesmo USDC.
        // Usa tradeSizeUsd (= tradeSizeBase × dexPrice = fixedTradeUsd) para reservar exatamente
        // o valor que será gasto no DEX + buffer de 1% para variação de preço.
        val usdcToReserve = tradeSizeUsd.multiply(BigDecimal("1.01")).setScale(2, RoundingMode.UP)
        var usdcReserved = false
        if (direction == TradeDirection.DEX_BUY) {
            if (!pairInventory.reserveUsdc(usdcToReserve)) {
                log.warn("[{}] USDC insuficiente no pool compartilhado — trade pulado.", pair.id)
                return
            }
            usdcReserved = true
        }

        try {
            // ── 9. Guard de spread fresco (pré-assinatura) ────────────────────
            val freshDexPrice = execution.withRetry("fetchDexPrice.guard[${pair.id}]") {
                execution.fetchDexPrice(pair)
            }
            if (freshDexPrice == null) {
                log.warn("[{}] Guard: DEX price indisponível.", pair.id)
                return
            }
            val freshSpread    = cexPrice.subtract(freshDexPrice).abs()
                .divide(cexPrice, 8, RoundingMode.HALF_UP)
            val freshDirection = TradeDirection.from(cexPrice, freshDexPrice)
            if (freshDirection != direction || freshSpread <= dynamicFloor) {
                log.warn("[{}] Guard: spread expirou {}% → {}% (min={}%)", pair.id,
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    freshSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    dynamicFloor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP))
                return
            }

            // ── 10. Despacho ──────────────────────────────────────────────────
            metrics.recordTrade(latencyMs)
            lastTradeTime = System.currentTimeMillis()

            log.info(objectMapper.writeValueAsString(TradeEvent(
                event   = "TRADE_DISPATCHING",
                stage   = "STRATEGY[HEDGE]",
                pair    = pair.id,
                side    = side,
                sizeBase = tradeSizeBase.setScale(6, RoundingMode.HALF_UP).toPlainString(),
                metrics = expectedMetrics,
                context = TradeContext(
                    wallet            = "Bot",
                    ethBalanceBefore  = baseBalance.toPlainString(),
                    usdcBalanceBefore = usdcBalance.toPlainString(),
                    usdcAllowance     = "N/A",
                    dexPrice          = freshDexPrice.toPlainString(),
                    poolFee           = pair.poolFee,
                    poolTickSpacing   = pair.poolTickSpacing,
                ),
            )))

            val hedgeResult = try {
                hedged.executePairHedgedTrade(
                    pair            = pair,
                    direction       = direction,
                    amount          = tradeSizeBase,
                    dexPrice        = freshDexPrice,
                    cexPrice        = cexPrice,
                    expectedMetrics = expectedMetrics,
                )
            } catch (e: Exception) {
                log.error(objectMapper.writeValueAsString(TradeEvent(
                    event = "TRADE_REVERT", stage = "HEDGE_DISPATCH",
                    pair = pair.id, side = side,
                    sizeBase = tradeSizeBase.toPlainString(),
                    error = TradeError(reason = e.message ?: "Unknown Error"),
                )))
                consecutiveReverts++
                checkKillSwitch()
                return
            }

            // ── 11. Resultado ─────────────────────────────────────────────────
            when {
                hedgeResult.success && !hedgeResult.splitFill -> {
                    consecutiveReverts = 0
                    pairInventory.refreshBalances()
                    log.info("[{}] lockedSpread={}%  net=\${}  cexOrder={}",
                        pair.id, hedgeResult.lockedSpreadPct,
                        hedgeResult.netProfitUsd, hedgeResult.cexOrderId)

                    // Patrimônio consolidado: DEX base×preço + DEX USDC + CEX USDC
                    // (CEX base token não é rastreado individualmente — incluído via rebalance)
                    val cexSnap    = cexInventory.snapshot()
                    val dexBaseUsd = pairInventory.cachedBaseBalance.multiply(cexPrice)
                        .setScale(2, RoundingMode.HALF_UP)
                    val dexUsdc    = pairInventory.currentUsdcBalance()
                        .setScale(2, RoundingMode.HALF_UP)
                    val cexUsdc    = cexSnap?.usdBalance?.setScale(2, RoundingMode.HALF_UP)
                        ?: BigDecimal.ZERO
                    val totalUsd   = dexBaseUsd.add(dexUsdc).add(cexUsdc)

                    val gainPct    = if (totalUsd > BigDecimal.ZERO)
                        hedgeResult.netProfitUsd
                            .divide(totalUsd, 6, RoundingMode.HALF_UP)
                            .multiply(BigDecimal("100"))
                            .setScale(4, RoundingMode.HALF_UP)
                    else null

                    telegram.sendTradeNotification(
                        side     = "HEDGE_SUCCESS[${pair.id}/${direction.label}]",
                        amount   = tradeSizeUsd.setScale(2, RoundingMode.HALF_UP),
                        deltaUsd = hedgeResult.netProfitUsd,
                        totalUsd = totalUsd,
                        gainPct  = gainPct,
                        txHash   = hedgeResult.dexTxHash ?: "N/A",
                    )
                }
                hedgeResult.splitFill -> {
                    log.warn("[{}] Split fill — DEX confirmado, CEX não preenchido.", pair.id)
                }
                else -> {
                    consecutiveReverts++
                    checkKillSwitch()
                }
            }
        } finally {
            // Libera reserva USDC em qualquer cenário (sucesso, falha, exception)
            if (usdcReserved) pairInventory.releaseUsdc(usdcToReserve)
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Atualiza [cachedLiquidity] via RPC se o cache expirou ([LIQUIDITY_TTL_MS]).
     * Silencioso em caso de falha — mantém o último valor válido.
     */
    private fun refreshLiquidityIfStale() {
        val now = System.currentTimeMillis()
        if (now - liquidityFetchedAtMs < LIQUIDITY_TTL_MS) return
        try {
            cachedLiquidity      = execution.fetchPoolLiquidity(pair)
            liquidityFetchedAtMs = now
        } catch (e: Exception) {
            log.debug("[{}] fetchPoolLiquidity falhou (usando cache): {}", pair.id, e.message)
        }
    }

    /**
     * Calcula o impacto de preço estimado para um trade desta [tradeSizeUsd] no par.
     *
     * Usa a liquidez in-range [cachedLiquidity] e a fórmula de reservas virtuais da
     * Uniswap V3/V4 para estimar o deslocamento de preço dentro do tick ativo:
     *
     *   vReserve0 = L / sqrt(priceRaw)   (reserva virtual do token0)
     *   vReserve1 = L × sqrt(priceRaw)   (reserva virtual do token1)
     *   impact    = amountIn_raw / vReserve  (fração do preço deslocada)
     *
     * Retorna [PairConfig.priceImpactEstPct] como fallback se a liquidez não estiver
     * disponível ou se a fórmula falhar.
     */
    private fun computePriceImpact(
        tradeSizeUsd: BigDecimal,
        dexPrice:     BigDecimal,
        direction:    TradeDirection,
    ): BigDecimal {
        val liquidity = cachedLiquidity
        if (liquidity == null || liquidity == BigInteger.ZERO) return pair.priceImpactEstPct

        return try {
            // priceRaw = quantidade de token1 por token0 em unidades brutas (sem ajuste decimal)
            val priceRaw = if (pair.baseIsToken0)
                dexPrice.divide(pair.decimalAdjustment, 30, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(dexPrice, 30, RoundingMode.HALF_UP)

            val sqrtPriceRaw = priceRaw.sqrt(java.math.MathContext(30))
            val L            = BigDecimal(liquidity)

            // DEX_BUY  → gasta USDC (token0 se base=token1, token1 se base=token0)
            // DEX_SELL → gasta base token
            // spendingToken0 = true quando token0 é o token gasto na swap
            val spendingToken0 = pair.baseIsToken0 != (direction == TradeDirection.DEX_BUY)

            val amountInRaw = when (direction) {
                TradeDirection.DEX_BUY  ->
                    tradeSizeUsd.multiply(BigDecimal.TEN.pow(pair.quoteToken.decimals))
                TradeDirection.DEX_SELL ->
                    tradeSizeUsd.divide(dexPrice, 30, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.TEN.pow(pair.baseToken.decimals))
            }

            val vReserve = if (spendingToken0)
                L.divide(sqrtPriceRaw, 30, RoundingMode.HALF_UP)
            else
                L.multiply(sqrtPriceRaw).setScale(30, RoundingMode.HALF_UP)

            if (vReserve <= BigDecimal.ZERO) return pair.priceImpactEstPct

            amountInRaw.divide(vReserve, 8, RoundingMode.HALF_UP)
                .max(pair.priceImpactEstPct)   // nunca abaixo do floor configurado
                .min(BigDecimal.ONE)            // clamp a 100%
        } catch (e: Exception) {
            log.debug("[{}] computePriceImpact falhou: {}", pair.id, e.message)
            pair.priceImpactEstPct
        }
    }

    private fun checkKillSwitch() {
        if (consecutiveReverts >= maxReverts) {
            cooldownUntil = System.currentTimeMillis() + cooldownMin * 60_000L
            log.warn("[{}] COOLDOWN: {} falhas consecutivas. Pausando {} min.",
                pair.id, consecutiveReverts, cooldownMin)
            consecutiveReverts = 0
        } else if (consecutiveReverts >= 3) {
            log.warn("[{}] {} falhas consecutivas — verifique slippage.", pair.id, consecutiveReverts)
        }
    }

    /**
     * Verifica se a Coinbase tem saldo suficiente para a perna CEX.
     *
     * DEX_SELL + CEX_BUY  → CEX precisa de USDC ≥ tradeSize × cexPrice × 1.01 + minCexQuoteReserve
     * DEX_BUY  + CEX_SELL → CEX precisa de base ≥ tradeSize + minCexBaseReserve
     */
    private fun checkCexBalance(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexPrice: BigDecimal,
    ): Boolean {
        val snap = cexInventory.snapshot() ?: run { cexInventory.refreshBalances() ?: return false }
        return when (direction) {
            TradeDirection.DEX_SELL -> {
                val required = tradeSizeBase.multiply(cexPrice)
                    .multiply(BigDecimal("1.01"))
                    .add(pair.minCexQuoteReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val ok = snap.usdBalance >= required
                if (!ok) log.warn("[{}] CEX USDC insuficiente — disp={} req={}",
                    pair.id, snap.usdBalance.setScale(2, RoundingMode.HALF_UP), required)
                ok
            }
            TradeDirection.DEX_BUY -> {
                val required = tradeSizeBase.add(pair.minCexBaseReserve).setScale(8, RoundingMode.HALF_UP)
                val now = System.currentTimeMillis()
                if (now - lastCexBaseRefreshMs > 60_000L) {
                    cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                    lastCexBaseRefreshMs = now
                }
                val baseBalance = cexInventory.getBaseBalance(pair.baseToken.symbol)
                    ?: cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                    ?: BigDecimal.ZERO
                val ok = baseBalance >= required
                if (!ok) log.warn("[{}] CEX {} insuficiente — disp={} req={}",
                    pair.id, pair.baseToken.symbol,
                    baseBalance.setScale(6, RoundingMode.HALF_UP), required)
                ok
            }
        }
    }

    private fun logStatusIfDue(assetNeeded: String) {
        val now = System.currentTimeMillis()
        if (now - lastStatusLogTime < STATUS_LOG_INTERVAL_MS) return
        lastStatusLogTime = now
        log.info("[{}] Aguardando {} para operar", pair.id, assetNeeded)
    }

    private fun logSkipMargin(
        side:           String,
        spread:         BigDecimal,
        profitUsd:      BigDecimal,
        totalCostUsd:   BigDecimal,
        netProfitUsd:   BigDecimal,
        priceImpactUsd: BigDecimal,
        tradeSize:      BigDecimal,
        cexPrice:       BigDecimal,
    ) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSkipLogTime < SKIP_LOG_INTERVAL_MS) return
        lastSkipLogTime = nowMs
        val slipTag = if (netProfitUsd <= BigDecimal.ZERO) "  ⚠SLIP<0" else ""
        log.warn(
            "SKIP[MARGIN][{}]  side={}  spread={}%  bruto=\${} ≤ custo=\${}{}  " +
            "│ impacto≈\${} líq=\${}",
            pair.id, side,
            spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
            profitUsd, totalCostUsd, slipTag,
            priceImpactUsd, netProfitUsd,
        )
    }
}
