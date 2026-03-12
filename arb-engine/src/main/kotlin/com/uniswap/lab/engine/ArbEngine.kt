package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Engine de arbitragem hedge delta-neutro para qualquer par ERC-20/USDC.
 *
 * Engine genérico de arbitragem para qualquer par configurado via [com.uniswap.lab.domain.models.PairConfig]. Suporta pares como
 * ETH/USDC, LINK/USDC, UNI/USDC etc. Usa [com.uniswap.lab.domain.models.PairConfig] para parametrizar todos os aspectos
 * específicos do par — tokens, pool V4, produto CEX e limites operacionais.
 *
 * NÃO é um @Service Spring — instanciado programaticamente pelo
 * [com.uniswap.lab.app.config.PairEngineConfig] a partir do YAML.
 * O ciclo de scheduling é gerenciado pelo mesmo PairEngineConfig.
 */
class ArbEngine(
    val pair:                    PairConfig,
    private val execution:       ExecutionService,
    private val poolReader:      PoolStateReader,
    private val hedged:          HedgedExecutionService,
    private val pairInventory:   PairInventoryService,
    private val cexInventory:    CexInventoryService,
    private val priceFeed:       OkxPriceFeed,
    private val dexFeed:         UniswapDexPriceFeed,
    private val metrics:         ArbitrageMetrics,
    private val telegram:        TelegramNotifier,
    private val objectMapper:    ObjectMapper,
    private val maxReverts:              Int        = 5,
    private val cooldownMin:             Long       = 5L,
    private val cexFeeProvider:         CexFeeProvider,
    private val cexTrade:               CexTradeClient,
    private val cooldownBetweenTradesMs: Long       = 3_000L,
    private val gasPriceGwei:           Double     = 0.1,
    private val loggingConfig:          ArbitrageLoggingConfig = ArbitrageLoggingConfig(),
) {
    private val log = LoggerFactory.getLogger(ArbEngine::class.java)

    @Volatile private var lastTradeTime          = 0L
    @Volatile private var lastSkipLogTime        = 0L
    @Volatile private var lastFloorLogTime       = 0L
    @Volatile private var lastStatusLogTime      = 0L
    @Volatile private var consecutiveReverts     = 0
    @Volatile private var cooldownUntil          = 0L
    @Volatile private var lastCexBaseRefreshMs   = 0L
    @Volatile private var lastCexQuoteRefreshMs  = 0L

    // Timestamps de rate-limit para cada motivo de skip genérico (NO_CEX_PRICE, etc.)
    private val lastSkipLogTimes = ConcurrentHashMap<String, Long>()

    @Volatile private var cachedLiquidity:      BigInteger? = null
    @Volatile private var liquidityFetchedAtMs: Long        = 0L

    private val gasPrice: BigInteger =
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()

    companion object {
        private val GAS_ESTIMATE = ExecutionService.GAS_ESTIMATE
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        private const val LIQUIDITY_TTL_MS = 30_000L
    }

    fun evaluate() {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return
        if (now - lastTradeTime < cooldownBetweenTradesMs) return

        val cexPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)
            ?: run { logSkipIfDue("NO_CEX_PRICE", "preço CEX (${pair.cexPriceFeedProductId}) indisponível — aguardando feed OKX"); return }
        val start    = System.currentTimeMillis()
        val dexPrice = dexFeed.latestPriceFor(pair)
            ?: execution.withRetry("fetchDexPrice[${pair.id}]") { poolReader.fetchDexPrice(pair) }
            ?: run { logSkipIfDue("NO_DEX_PRICE", "preço DEX indisponível — sem dado WebSocket nem RPC"); return }

        val spread    = cexPrice.subtract(dexPrice).abs().divide(cexPrice, 8, RoundingMode.HALF_UP)
        val direction = TradeDirection.from(cexPrice, dexPrice)
        val side      = direction.label
        val defaults  = pairInventory.getDefaults()

        refreshLiquidityIfStale()

        val ethBalance = try { pairInventory.getEthBalance() }
            catch (e: Exception) { log.warn("[{}] Falha ao ler saldo ETH: {}", pair.id, e.message); return }

        val baseBalance: BigDecimal
        val usdcBalance: BigDecimal

        when (direction) {
            TradeDirection.DEX_SELL -> {
                baseBalance = try { pairInventory.getBaseBalance() }
                    catch (e: Exception) { return }
                usdcBalance = BigDecimal.ZERO
                // Para baseIsNativeEth=true: getBaseBalance() já desconta gasReserveEth
                // Para ERC-20: usable = baseBalance (sem gasReserve deduzida automaticamente)
                val usable = if (pair.baseIsNativeEth) baseBalance
                             else baseBalance.subtract(pair.gasReserveEth).max(BigDecimal.ZERO)
                if (usable <= BigDecimal.ZERO) {
                    val minStr = pair.tradeSizeUsd
                        ?.divide(cexPrice, pair.baseToken.decimals, RoundingMode.UP)
                        ?.let { " (mín: ~${it.stripTrailingZeros().toPlainString()} ${pair.baseToken.symbol} ≈ \$${pair.tradeSizeUsd!!.setScale(2, RoundingMode.HALF_UP)})" }
                        ?: ""
                    logStatusIfDue("DEX sem ${pair.baseToken.symbol} — saldo: ${baseBalance.setScale(6, RoundingMode.DOWN)}$minStr")
                    return
                }
            }
            TradeDirection.DEX_BUY -> {
                usdcBalance = pairInventory.currentUsdcBalance()
                if (usdcBalance < pair.minQuoteToBuy) {
                    logStatusIfDue("DEX sem USDC suficiente — saldo: \$${usdcBalance.setScale(2, RoundingMode.DOWN)} (mín: \$${pair.minQuoteToBuy.setScale(2, RoundingMode.HALF_UP)})")
                    return
                }
                baseBalance = BigDecimal.ZERO
            }
        }

        val fixedTradeUsd = pair.tradeSizeUsd
        val tradeSizeBase: BigDecimal = when (direction) {
            TradeDirection.DEX_SELL -> {
                val usable = if (pair.baseIsNativeEth) baseBalance
                             else baseBalance.subtract(pair.gasReserveEth).max(BigDecimal.ZERO)
                if (fixedTradeUsd != null)
                    fixedTradeUsd.divide(cexPrice, pair.baseToken.decimals, RoundingMode.DOWN).min(usable)
                else
                    usable.multiply(defaults.tradeSizeFactor).setScale(pair.baseToken.decimals, RoundingMode.DOWN)
            }
            TradeDirection.DEX_BUY -> {
                val usableUsdc = if (fixedTradeUsd != null) fixedTradeUsd.min(usdcBalance)
                else usdcBalance.multiply(defaults.tradeSizeFactor)
                if (dexPrice > BigDecimal.ZERO)
                    usableUsdc.divide(dexPrice, pair.baseToken.decimals, RoundingMode.DOWN)
                else return
            }
        }
        if (tradeSizeBase <= BigDecimal.ZERO) {
            logSkipIfDue("ZERO_SIZE", "tradeSizeBase=0 — saldo disponível insuficiente para o fator configurado")
            return
        }

        val tradeSizeUsd = when (direction) {
            TradeDirection.DEX_BUY  -> tradeSizeBase.multiply(dexPrice)
            TradeDirection.DEX_SELL -> tradeSizeBase.multiply(cexPrice)
        }.setScale(4, RoundingMode.HALF_UP)
        val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(gasPrice))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)

        val poolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val cexFeeUsd  = cexFeeProvider.getTakerFeeRate().multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        val minNetProfit = pair.minNetProfitUsd ?: defaults.minNetProfitUsd
        val dynamicFloor = pairInventory.calculateDynamicMinSpread(
            tradeSizeUsd, gasCostUsd, poolFeeUsd, cexFeeUsd, pair.minNetProfitUsd)
        if (spread <= dynamicFloor) { logSkipFloor(side, spread, dynamicFloor); return }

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

        if (!checkCexBalance(direction, tradeSizeBase, cexPrice)) {
            if (!tryOpportunisticCexConversion(direction, tradeSizeBase, cexPrice, netProfitUsd, minNetProfit)) {
                log.warn("[{}] CEX sem saldo — conversão oportunista inviável — trade pulado.", pair.id)
                return
            }
        }

        if (!execution.checkPairTradeBalance(
                pair           = pair,
                direction      = direction,
                amount         = tradeSizeBase,
                dexPrice       = dexPrice,
                ethBalance     = ethBalance,
                preloadedBase  = if (direction == TradeDirection.DEX_SELL) baseBalance else null,
                preloadedQuote = if (direction == TradeDirection.DEX_BUY) usdcBalance else null,
            )
        ) return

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
            val freshDexPrice = execution.withRetry("fetchDexPrice.guard[${pair.id}]") {
                poolReader.fetchDexPrice(pair)
            }
            if (freshDexPrice == null) {
                log.warn("[{}] Guard: DEX price indisponível.", pair.id)
                return
            }
            val freshSpread    = cexPrice.subtract(freshDexPrice).abs().divide(cexPrice, 8, RoundingMode.HALF_UP)
            val freshDirection = TradeDirection.from(cexPrice, freshDexPrice)
            if (freshDirection != direction || freshSpread <= dynamicFloor) {
                log.warn("[{}] Guard: spread expirou {}% → {}% (min={}%)", pair.id,
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    freshSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    dynamicFloor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP))
                return
            }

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

            when {
                hedgeResult.success && !hedgeResult.splitFill -> {
                    consecutiveReverts = 0
                    pairInventory.refreshBalances()
                    log.info("[{}] lockedSpread={}%  net=\${}  cexOrder={}",
                        pair.id, hedgeResult.lockedSpreadPct,
                        hedgeResult.netProfitUsd, hedgeResult.cexOrderId)

                    val cexSnap    = cexInventory.snapshot()
                    val dexBaseUsd = pairInventory.cachedBaseBalance.multiply(cexPrice)
                        .setScale(2, RoundingMode.HALF_UP)
                    val dexUsdc    = pairInventory.currentUsdcBalance().setScale(2, RoundingMode.HALF_UP)
                    val cexUsdc    = cexSnap?.usdBalance?.setScale(2, RoundingMode.HALF_UP) ?: BigDecimal.ZERO
                    val dexUsd     = dexBaseUsd.add(dexUsdc)
                    val totalUsd   = dexUsd.add(cexUsdc)

                    val gainPct = if (totalUsd > BigDecimal.ZERO)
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
                        dexUsd   = dexUsd,
                        cexUsd   = cexUsdc,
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
            if (usdcReserved) pairInventory.releaseUsdc(usdcToReserve)
        }
    }

    private fun refreshLiquidityIfStale() {
        val now = System.currentTimeMillis()
        if (now - liquidityFetchedAtMs < LIQUIDITY_TTL_MS) return
        try {
            cachedLiquidity      = poolReader.fetchPoolLiquidity(pair)
            liquidityFetchedAtMs = now
        } catch (e: Exception) {
            log.debug("[{}] fetchPoolLiquidity falhou (usando cache): {}", pair.id, e.message)
        }
    }

    private fun computePriceImpact(
        tradeSizeUsd: BigDecimal,
        dexPrice:     BigDecimal,
        direction:    TradeDirection,
    ): BigDecimal {
        val liquidity = cachedLiquidity
        if (liquidity == null || liquidity == BigInteger.ZERO) return pair.priceImpactEstPct

        return try {
            val priceRaw = if (pair.baseIsToken0)
                dexPrice.divide(pair.decimalAdjustment, 30, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(dexPrice, 30, RoundingMode.HALF_UP)

            val sqrtPriceRaw = priceRaw.sqrt(java.math.MathContext(30))
            val L            = BigDecimal(liquidity)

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
                .max(pair.priceImpactEstPct)
                .min(BigDecimal.ONE)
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
     * Tenta converter apenas o shortfall de saldo no CEX via market order,
     * desde que o lucro líquido pós-conversão ainda supere [minNetProfit].
     *
     * Chamado quando [checkCexBalance] retorna false e
     * [PairConfig.opportunisticConversionEnabled] = true.
     *
     * DEX_SELL: CEX precisa de USDT → vende o shortfall de base no CEX.
     * DEX_BUY:  CEX precisa de base → compra o shortfall de base com USDT no CEX.
     */
    private fun tryOpportunisticCexConversion(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexPrice: BigDecimal,
        netProfitUsd: BigDecimal,
        minNetProfit: BigDecimal,
    ): Boolean {
        if (!pair.opportunisticConversionEnabled) return false

        val feeRate = cexFeeProvider.getTakerFeeRate()

        return try { when (direction) {

            TradeDirection.DEX_SELL -> {
                // CEX needs USDT → sell base shortfall
                val snap = cexInventory.snapshot() ?: return false
                val required = tradeSizeBase.multiply(cexPrice)
                    .multiply(BigDecimal("1.01")).add(pair.minCexQuoteReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val shortfallUsdt = required.subtract(snap.usdBalance).max(BigDecimal.ZERO)
                if (shortfallUsdt <= BigDecimal.ZERO) return true
                // Shortfall residual < $1: buffer de 1% em 'required' cobre o slippage — prossegue
                if (shortfallUsdt < BigDecimal.ONE) return true

                // +0.5% sobre o shortfall para absorver spread bid/ask da ordem de mercado
                val baseToSell = shortfallUsdt.multiply(BigDecimal("1.005"))
                    .divide(cexPrice, pair.cexBaseDecimals, RoundingMode.UP)
                val baseAvail = cexInventory.getBaseBalance(pair.baseToken.symbol) ?: return false
                if (baseAvail < baseToSell) {
                    log.warn("[{}][OPP_CONV] CEX sem {} suficiente para vender (disp={} req={}) — tentando fallback",
                        pair.id, pair.baseToken.symbol, baseAvail.setScale(6, RoundingMode.HALF_UP), baseToSell)
                    return tryFallbackTokenConversion(shortfallUsdt, required, feeRate, netProfitUsd, minNetProfit)
                }
                val convCost = feeRate.multiply(shortfallUsdt).setScale(4, RoundingMode.HALF_UP)
                if (netProfitUsd.subtract(convCost) < minNetProfit) {
                    log.info("[{}][OPP_CONV] Inviável: net=\${} - convCost=\${} < min=\${}",
                        pair.id, netProfitUsd, convCost, minNetProfit)
                    return false
                }
                log.info("[{}][OPP_CONV] SELL {} {} → ~\${} USDT (custo conv ~\${})",
                    pair.id, baseToSell, pair.baseToken.symbol,
                    shortfallUsdt.setScale(2, RoundingMode.HALF_UP), convCost)
                telegram.sendTradeNotification(
                    side     = "OPP_CONV_SELL[${pair.id}]",
                    amount   = shortfallUsdt.setScale(2, RoundingMode.HALF_UP),
                    deltaUsd = convCost.negate(),
                    totalUsd = BigDecimal.ZERO,
                    txHash   = "CEX_OPP_CONV",
                )
                cexTrade.placeMarketOrder(
                    productId     = pair.cexTradingProductId,
                    side          = "SELL",
                    baseSize      = baseToSell,
                    quoteSize     = null,
                    clientOrderId = UUID.randomUUID().toString().replace("-", ""),
                )
                Thread.sleep(500)
                cexInventory.refreshBalances()
                val snapAfter = cexInventory.snapshot() ?: return false
                val ok = snapAfter.usdBalance >= required
                if (!ok) log.warn("[{}][OPP_CONV] USDT pós-conversão ainda insuficiente (disp={} req={})",
                    pair.id, snapAfter.usdBalance.setScale(2, RoundingMode.HALF_UP), required)
                ok
            }

            TradeDirection.DEX_BUY -> {
                // CEX needs base → buy base shortfall with USDT
                val required = tradeSizeBase.add(pair.minCexBaseReserve).setScale(8, RoundingMode.HALF_UP)
                val baseAvail = cexInventory.getBaseBalance(pair.baseToken.symbol) ?: BigDecimal.ZERO
                val shortfallBase = required.subtract(baseAvail).max(BigDecimal.ZERO)
                if (shortfallBase <= BigDecimal.ZERO) return true
                // Shortfall residual em USD < $1: buffer de 1% em 'required' cobre — prossegue
                if (shortfallBase.multiply(cexPrice) < BigDecimal.ONE) return true

                // +0.5% no shortfall para absorver spread ask/bid da ordem de mercado
                val shortfallUsd = shortfallBase.multiply(BigDecimal("1.005")).multiply(cexPrice)
                    .multiply(BigDecimal("1.01")).setScale(2, RoundingMode.UP)
                val snap = cexInventory.snapshot() ?: return false
                if (snap.usdBalance < shortfallUsd) {
                    log.warn("[{}][OPP_CONV] CEX sem USDT para comprar {} (disp={} req={}) — tentando fallback",
                        pair.id, pair.baseToken.symbol,
                        snap.usdBalance.setScale(2, RoundingMode.HALF_UP), shortfallUsd)
                    if (!tryFallbackTokenConversion(shortfallUsd, shortfallUsd, feeRate, netProfitUsd, minNetProfit)) return false
                    val snapRefreshed = cexInventory.snapshot() ?: return false
                    if (snapRefreshed.usdBalance < shortfallUsd) {
                        log.warn("[{}][OPP_CONV] USDT pós-fallback ainda insuficiente (disp={} req={})",
                            pair.id, snapRefreshed.usdBalance.setScale(2, RoundingMode.HALF_UP), shortfallUsd)
                        return false
                    }
                }
                val convCost = feeRate.multiply(shortfallUsd).setScale(4, RoundingMode.HALF_UP)
                if (netProfitUsd.subtract(convCost) < minNetProfit) {
                    log.info("[{}][OPP_CONV] Inviável: net=\${} - convCost=\${} < min=\${}",
                        pair.id, netProfitUsd, convCost, minNetProfit)
                    return false
                }
                log.info("[{}][OPP_CONV] BUY ~{} {} com ~\${} USDT (custo conv ~\${})",
                    pair.id, shortfallBase.setScale(pair.cexBaseDecimals, RoundingMode.HALF_UP),
                    pair.baseToken.symbol, shortfallUsd, convCost)
                telegram.sendTradeNotification(
                    side     = "OPP_CONV_BUY[${pair.id}]",
                    amount   = shortfallUsd,
                    deltaUsd = convCost.negate(),
                    totalUsd = BigDecimal.ZERO,
                    txHash   = "CEX_OPP_CONV",
                )
                cexTrade.placeMarketOrder(
                    productId     = pair.cexTradingProductId,
                    side          = "BUY",
                    baseSize      = null,
                    quoteSize     = shortfallUsd,
                    clientOrderId = UUID.randomUUID().toString().replace("-", ""),
                )
                Thread.sleep(500)
                cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                val balAfter = cexInventory.getBaseBalance(pair.baseToken.symbol) ?: return false
                val ok = balAfter >= required
                if (!ok) log.warn("[{}][OPP_CONV] Base pós-conversão ainda insuficiente (disp={} req={})",
                    pair.id, balAfter.setScale(6, RoundingMode.HALF_UP), required)
                ok
            }
        } } catch (e: Exception) {
            log.warn("[{}][OPP_CONV] Falha na conversão oportunista — trade pulado: {}", pair.id, e.message)
            false
        }
    }

    /**
     * Vende um token de fallback configurado para obter USDT suficiente.
     * Itera [pair.cexFallbackConversionTokens] em ordem, executa o primeiro viável.
     */
    private fun tryFallbackTokenConversion(
        shortfallUsdt: BigDecimal,
        requiredUsdt:  BigDecimal,
        feeRate:       BigDecimal,
        netProfitUsd:  BigDecimal,
        minNetProfit:  BigDecimal,
    ): Boolean {
        if (pair.cexFallbackConversionTokens.isEmpty()) return false
        for (fallback in pair.cexFallbackConversionTokens) {
            val (bid, _) = try { cexTrade.getBestBidAsk(fallback.productId) }
                           catch (e: Exception) {
                               log.warn("[{}][OPP_CONV_FALLBACK] Erro ao obter bid para {}: {}", pair.id, fallback.symbol, e.message)
                               continue
                           }
            if (bid <= BigDecimal.ZERO) continue
            val sizeToSell = shortfallUsdt.multiply(BigDecimal("1.005"))
                .divide(bid, fallback.baseDecimals, RoundingMode.UP)
            val avail = cexInventory.refreshBaseBalance(fallback.symbol) ?: continue
            if (avail < sizeToSell) {
                log.warn("[{}][OPP_CONV_FALLBACK] Sem {} suficiente (disp={} req={})",
                    pair.id, fallback.symbol, avail.setScale(6, RoundingMode.HALF_UP), sizeToSell)
                continue
            }
            val convCost = feeRate.multiply(shortfallUsdt).setScale(4, RoundingMode.HALF_UP)
            if (netProfitUsd.subtract(convCost) < minNetProfit) {
                log.info("[{}][OPP_CONV_FALLBACK] Inviável com {}: net=\${} - cost=\${} < min=\${}",
                    pair.id, fallback.symbol, netProfitUsd, convCost, minNetProfit)
                continue
            }
            log.info("[{}][OPP_CONV_FALLBACK] SELL {} {} → ~\${} USDT (custo conv ~\${})",
                pair.id, sizeToSell, fallback.symbol,
                shortfallUsdt.setScale(2, RoundingMode.HALF_UP), convCost)
            telegram.sendTradeNotification(
                side     = "OPP_CONV_FALLBACK[${pair.id}]",
                amount   = shortfallUsdt.setScale(2, RoundingMode.HALF_UP),
                deltaUsd = convCost.negate(),
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX_FALLBACK",
            )
            cexTrade.placeMarketOrder(
                productId     = fallback.productId,
                side          = "SELL",
                baseSize      = sizeToSell,
                quoteSize     = null,
                clientOrderId = UUID.randomUUID().toString().replace("-", ""),
            )
            Thread.sleep(500)
            cexInventory.refreshBalances()
            val snapAfter = cexInventory.snapshot() ?: return false
            return snapAfter.usdBalance >= requiredUsdt
        }
        return false
    }

    private fun checkCexBalance(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexPrice: BigDecimal,
    ): Boolean {
        return when (direction) {
            TradeDirection.DEX_SELL -> {
                val now = System.currentTimeMillis()
                if (now - lastCexQuoteRefreshMs > 30_000L) {
                    cexInventory.refreshBalances()
                    lastCexQuoteRefreshMs = now
                }
                val snap = cexInventory.snapshot() ?: return false
                val required = tradeSizeBase.multiply(cexPrice)
                    .multiply(BigDecimal("1.01"))
                    .add(pair.minCexQuoteReserve)
                    .setScale(2, RoundingMode.HALF_UP)
                val ok = snap.usdBalance >= required
                if (!ok) log.warn("[{}] CEX USDT insuficiente — disp={} req={}",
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

    private fun logStatusIfDue(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastStatusLogTime < loggingConfig.statusLogIntervalMs) return
        lastStatusLogTime = now
        log.info("[{}] {}", pair.id, message)
    }

    private fun logSkipFloor(side: String, spread: BigDecimal, floor: BigDecimal) {
        if (!loggingConfig.skipLogsEnabled) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastFloorLogTime < loggingConfig.skipLogIntervalMs) return
        lastFloorLogTime = nowMs
        val gap = spread.subtract(floor).multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
        log.info(
            "SKIP[FLOOR][{}]  side={}  spread={}%  floor={}%  gap={}%",
            pair.id, side,
            spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
            floor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
            gap,
        )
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
        if (!loggingConfig.skipLogsEnabled) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSkipLogTime < loggingConfig.skipLogIntervalMs) return
        lastSkipLogTime = nowMs
        val slipTag = if (netProfitUsd <= BigDecimal.ZERO) "  ⚠SLIP<0" else ""
        log.warn(
            "SKIP[MARGIN][{}]  side={}  spread={}%  bruto=\${} ≤ custo=\${}{}  │ impacto≈\${} líq=\${}",
            pair.id, side,
            spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
            profitUsd, totalCostUsd, slipTag,
            priceImpactUsd, netProfitUsd,
        )
    }

    /**
     * Loga um motivo de skip genérico com rate-limit por [reason].
     * Silencioso se [ArbitrageLoggingConfig.skipLogsEnabled] = false.
     */
    private fun logSkipIfDue(reason: String, detail: String) {
        if (!loggingConfig.skipLogsEnabled) return
        val now = System.currentTimeMillis()
        val last = lastSkipLogTimes[reason] ?: 0L
        if (now - last < loggingConfig.skipLogIntervalMs) return
        lastSkipLogTimes[reason] = now
        log.info("SKIP[{}][{}]  {}", reason, pair.id, detail)
    }
}
