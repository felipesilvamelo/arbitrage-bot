package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.BestBookCexRouter
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexRouter
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Engine de arbitragem hedge delta-neutro para pares nativos ETH/USDC.
 *
 * Focado exclusivamente na execução de pares onde o token base é ETH nativo
 * (baseIsNativeEth = true). Toda a lógica de routing e sizing para pares ERC-20
 * exóticos foi extraída para [AltArbEngine].
 *
 * NÃO é um @Service Spring — instanciado programaticamente pelo
 * [com.uniswap.lab.app.config.PairEngineConfig] a partir do YAML.
 * O ciclo de scheduling é gerenciado pelo mesmo PairEngineConfig.
 */
open class ArbEngine(
    val pair:                    PairConfig,
    private val execution:       ExecutionService,
    private val poolReader:      PoolStateReader,
    private val hedged:          HedgedExecutionService,
    protected val pairInventory: PairInventoryService,
    protected val cexInventory:  CexInventoryService,
    protected val priceFeed:     OkxPriceFeed,
    private val dexFeed:         UniswapDexPriceFeed,
    private val metrics:         ArbitrageMetrics,
    private val telegram:        TelegramNotifier,
    private val objectMapper:    ObjectMapper,
    private val maxReverts:              Int        = 5,
    private val cooldownMin:             Long       = 5L,
    private val cexFeeProvider:         CexFeeProvider,
    private val cooldownBetweenTradesMs: Long       = 3_000L,
    private val gasPriceGwei:           Double     = 0.1,
    private val loggingConfig:          ArbitrageLoggingConfig = ArbitrageLoggingConfig(),
    /**
     * Registro das exchanges CEX ativas para este engine.
     * Mapeia exchangeId → (CexTradeClient, orderBookProvider).
     * Não existe exchange "primária" — o [BestBookCexRouter] seleciona a melhor a cada ciclo.
     */
    private val cexRegistry: CexClientRegistry,
    /**
     * Cache de funding rates para contratos PERP.
     * Obrigatório — trades PERP DEVEM considerar o custo de funding na avaliação P&L.
     * Injetado pelo [com.uniswap.lab.app.config.PairEngineConfig].
     */
    private val fundingRateService: CexFundingRateService,
    /**
     * Limite de perda acumulada por sessão em USD.
     * Quando sessionNetPnl < -dailyLossLimitUsd, o engine entra em cooldown permanente.
     * null = desabilitado. Configurado via arbitrage.exit.daily-loss-limit-usd no YAML.
     */
    private val dailyLossLimitUsd: BigDecimal? = null,
    /**
     * Número máximo de posições PERP abertas simultaneamente.
     * Novos trades PERP são rejeitados quando hedged.openPerpCount() >= maxConcurrentPerpPositions.
     * Leitura sem I/O: O(1). Configurado via arbitrage.exit.max-concurrent-perp-positions no YAML.
     */
    private val maxConcurrentPerpPositions: Int = 5,
    /**
     * Oracle dinâmico de gas price (EIP-1559) para cálculo preciso de custo de gas.
     * Sobrepõe o [gasPriceGwei] estático do YAML com leitura dinâmica do nó RPC.
     */
    private val gasPriceOracle: com.uniswap.lab.core.blockchain.GasPriceOracle,
    /**
     * Agregador GLOBAL de P&L por sessão — compartilhado entre todos os engines.
     * Resolve o problema do kill-switch per-engine: agora o daily loss limit é global.
     * Se null, usa o sessionNetPnl local como fallback (compatibilidade).
     */
    private val sessionPnlAggregator: SessionPnlAggregator? = null,
    /**
     * Kill-switch dinâmico SPOT/PERP.
     * null (padrão) = flags desativadas — todos os candidatos são aceitos.
     * Leitura O(1) via AtomicBoolean; zero I/O no hot-path.
     */
    private val toggleService: TradingModeToggleService? = null,
) {
    private val log = LoggerFactory.getLogger(this::class.java)

    @Volatile private var lastTradeTime          = 0L
    @Volatile private var lastSkipLogTime        = 0L
    @Volatile private var lastFloorLogTime       = 0L
    @Volatile private var lastStatusLogTime      = 0L
    // Circuit breaker por direção: falhas de DEX_SELL e DEX_BUY são contadas separadamente
    // para evitar que reverts de uma direção entrem em cooldown na outra.
    @Volatile private var sellReverts            = 0
    @Volatile private var buyReverts             = 0
    @Volatile private var sellCooldownUntil      = 0L
    @Volatile private var buyCooldownUntil       = 0L
    // Cooldown global P&L (detecta prejuízo acumulado — afeta ambas direções)
    @Volatile private var cooldownUntil          = 0L
    @Volatile private var lastCexBaseRefreshMs   = 0L
    @Volatile private var lastCexQuoteRefreshMs  = 0L

    // Circuit breaker de P&L real — detecta lucros fictícios acumulados
    @Volatile private var sessionReportedPnl         = BigDecimal.ZERO
    @Volatile private var sessionRealPnlCheckCount   = 0
    private val REAL_PNL_CHECK_WINDOW                = 3

    // Kill-switch de perda acumulada por sessão.
    // Acumula netProfitUsd de trades bem-sucedidos. Negativo = prejuízo de sessão.
    // Nunca reseta (intencionalmente) — requer restart para retomar após kill.
    private val sessionNetPnl = java.util.concurrent.atomic.AtomicReference(BigDecimal.ZERO)

    // Timestamps de rate-limit para cada motivo de skip genérico (NO_CEX_PRICE, etc.)
    private val lastSkipLogTimes = ConcurrentHashMap<String, Long>()

    @Volatile private var cachedLiquidity:      BigInteger? = null
    @Volatile private var liquidityFetchedAtMs: Long        = 0L

    private val fallbackGasPrice: BigInteger =
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()

    /** Gas price dinâmico via EIP-1559 oracle, fallback para config YAML. */
    private fun currentGasPriceWei(): BigInteger = try {
        gasPriceOracle.fetchEip1559Params().effectiveGasPriceWei
    } catch (e: Exception) {
        fallbackGasPrice
    }

    companion object {
        private val GAS_ESTIMATE = ExecutionService.GAS_ESTIMATE
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        private const val LIQUIDITY_TTL_MS = 5_000L

        /** Buffer padrão de saldo CEX quando o par não define cexBalanceBufferPct. */
        val DEFAULT_CEX_BALANCE_BUFFER = BigDecimal("1.005")

        /**
         * Floor/fallback de impacto de preço DEX usado quando [PairConfig.priceImpactEstPct] é null.
         * 0.0005 = 5 bps — adequado para pools profundas (ETH, cbBTC).
         * Pools rasas recebem valor maior via calibração automática no startup.
         */
        val DEFAULT_PRICE_IMPACT_EST_PCT = BigDecimal("0.0005")

        /**
         * Router CEX compartilhado: stateless, thread-safe, instanciado uma única vez.
         * Seleciona a exchange com melhor bid (DEX_SELL) ou menor ask (DEX_BUY).
         */
        private val CEX_ROUTER = BestBookCexRouter()
    }

    fun evaluate() {
        // ── Graceful shutdown guard ────────────────────────────────────────────
        if (hedged.isShuttingDown()) return

        val now = System.currentTimeMillis()

        // ── Kill-switch: limite de perda por sessão ────────────────────────────
        // Verificado antes do cooldown para garantir que permanece inativo mesmo
        // após o cooldownUntil expirar. Requer restart manual para retomar.
        // Prioriza agregador global (soma todos os engines) quando disponível.
        val globalKillTriggered = sessionPnlAggregator?.isKillSwitchTriggered() ?: false
        val localKillTriggered = dailyLossLimitUsd != null && sessionNetPnl.get() < dailyLossLimitUsd.negate()
        if (globalKillTriggered || localKillTriggered) {
            if (now >= cooldownUntil) {
                val source = if (globalKillTriggered) "GLOBAL" else "LOCAL"
                val pnlValue = if (globalKillTriggered)
                    sessionPnlAggregator?.currentPnl() ?: sessionNetPnl.get()
                else sessionNetPnl.get()
                log.error(
                    "[KILL-SWITCH-{}][{}] Limite de perda de sessão atingido: acumulado=\${} limite=\${}. " +
                    "Bot pausado — reinicie para retomar.",
                    source, pair.id,
                    pnlValue.setScale(2, RoundingMode.HALF_UP),
                    (dailyLossLimitUsd ?: BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP),
                )
                cooldownUntil = Long.MAX_VALUE / 2  // cooldown efetivamente permanente
            }
            return
        }

        if (now < cooldownUntil) return
        if (now - lastTradeTime < cooldownBetweenTradesMs) return

        // ── Candidatos CEX: todas as exchanges configuradas para este par ────────
        // Sem exchange "primária": todas são iguais. CexRouter seleciona a melhor por bid/ask.
        val cexCandidates = pair.cexCandidates.mapNotNull { cexConfig ->
            // Feature flags: O(1) sem I/O — verificado antes de qualquer chamada de rede
            if (cexConfig.tradeType == CexTradeType.PERP && toggleService?.isPerpEnabled == false) return@mapNotNull null
            if (cexConfig.tradeType == CexTradeType.SPOT && toggleService?.isSpotEnabled == false) return@mapNotNull null
            val client = cexRegistry.getClient(cexConfig.exchangeId) ?: return@mapNotNull null
            val book = cexRegistry.getBook(cexConfig.exchangeId, cexConfig.productId)
                ?: runCatching { client.getOrderBookDepth(cexConfig.productId, levels = 10) }.getOrNull()
                ?: return@mapNotNull null
            if (book.bestBid <= BigDecimal.ZERO || book.bestAsk <= BigDecimal.ZERO) return@mapNotNull null
            CexRouter.CexCandidate(client, cexConfig.productId, book, cexConfig.tradeType)
        }
        if (cexCandidates.isEmpty()) {
            val allModeDisabled = toggleService != null && pair.cexCandidates.isNotEmpty() &&
                pair.cexCandidates.all { c ->
                    (c.tradeType == CexTradeType.PERP && !toggleService.isPerpEnabled) ||
                    (c.tradeType == CexTradeType.SPOT && !toggleService.isSpotEnabled)
                }
            if (allModeDisabled) logSkipIfDue("DISABLED_MODE", "Modo de negociação desabilitado via painel de controle")
            else logSkipIfDue("NO_CEX_BOOK", "nenhuma exchange ativa com book válido para ${pair.id}")
            return
        }
        // Primeiro candidato válido: usado para determinação inicial de direção e mid-price.
        // O CexRouter selecionará o vencedor real após o cálculo de direção.
        var bookDepth = cexCandidates.first().orderBook
        var cexBid = bookDepth.bestBid
        var cexAsk = bookDepth.bestAsk
        val cexMidPrice = cexBid.add(cexAsk).divide(BigDecimal.TWO, 8, RoundingMode.HALF_UP)

        val start = System.currentTimeMillis()

        // ── Smart Order Routing — DEX: seleciona fee tier com melhor spread líquido ──
        // effectivePair pode ter poolFee/poolTickSpacing diferente do par configurado.
        var effectivePair: PairConfig = pair
        val dexPrice: BigDecimal
        val direction: TradeDirection

        if (pair.multiFeeEnabled) {
            val poolOffers = poolReader.fetchAllActivePrices(pair)
            if (poolOffers.isEmpty()) {
                logSkipIfDue("NO_DEX_PRICE", "nenhuma pool V4 ativa — multi-fee SOR vazio para ${pair.id}")
                return
            }
            // Para cada pool, calcula spread líquido em ambas as direções (considerando pool fee)
            // DEX_SELL: recebemos price*(1-feePct) na DEX, pagamos cexAsk na CEX → lucro se diff > 0
            // DEX_BUY:  pagamos price*(1+feePct) na DEX, recebemos cexBid na CEX → lucro se diff > 0
            val FEE_SCALE = BigDecimal("1000000")
            data class PoolNetOffer(val feeTier: Int, val tickSpacing: Int, val price: BigDecimal,
                                    val direction: TradeDirection, val netSpread: BigDecimal)
            val best = poolOffers.flatMap { offer ->
                val feePct = BigDecimal(offer.feeTier).divide(FEE_SCALE, 8, RoundingMode.HALF_UP)
                val sellSpread = offer.price.multiply(BigDecimal.ONE.subtract(feePct)).subtract(cexAsk)
                val buySpread  = cexBid.subtract(offer.price.multiply(BigDecimal.ONE.add(feePct)))
                listOf(
                    PoolNetOffer(offer.feeTier, offer.tickSpacing, offer.price, TradeDirection.DEX_SELL, sellSpread),
                    PoolNetOffer(offer.feeTier, offer.tickSpacing, offer.price, TradeDirection.DEX_BUY,  buySpread),
                )
            }.filter { it.netSpread > BigDecimal.ZERO }
             .maxByOrNull { it.netSpread }

            if (best == null) {
                logSkipIfDue("NO_SPREAD_MULTI", "nenhuma pool V4 com spread positivo após taxa de pool [${pair.id}]")
                return
            }
            dexPrice      = best.price
            direction     = best.direction
            effectivePair = pair.copy(poolFee = best.feeTier, poolTickSpacing = best.tickSpacing)
            log.debug("[SOR-DEX][{}] fee={}bps  spread={}%  dir={}",
                pair.id, best.feeTier / 100,
                best.netSpread.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
                best.direction.label)
        } else {
            dexPrice  = dexFeed.latestPriceFor(pair)
                ?: execution.withRetry("fetchDexPrice[${pair.id}]") { poolReader.fetchDexPrice(pair) }
                ?: run { logSkipIfDue("NO_DEX_PRICE", "preço DEX indisponível — sem dado WebSocket nem RPC"); return }
            direction = TradeDirection.from(cexMidPrice, dexPrice)
        }

        // Cooldown direcional: DEX_SELL e DEX_BUY têm contadores independentes de reverts
        val directionCooldown = if (direction == TradeDirection.DEX_SELL) sellCooldownUntil else buyCooldownUntil
        if (now < directionCooldown) return

        // ── Smart Order Routing — CEX: seleciona exchange com melhor bid/ask real ─
        // Seleciona o vencedor da lista de candidatos para a direção determinada.
        // effectivePair recebe o productId do vencedor para que HedgedExecutionService
        // use o product ID correto ao submeter a ordem CEX.
        val winner = CEX_ROUTER.selectBest(direction, cexCandidates) ?: cexCandidates.first()
        var effectiveCexClient: CexTradeClient = winner.client
        val winnerTradeType: CexTradeType = winner.tradeType
        if (winner.productId != cexCandidates.first().productId) {
            cexBid        = winner.orderBook.bestBid
            cexAsk        = winner.orderBook.bestAsk
            bookDepth     = winner.orderBook
            log.debug("[SOR-CEX][{}] vencedor: {} (bid={} ask={} type={})",
                pair.id, winner.productId,
                winner.orderBook.bestBid.setScale(4, RoundingMode.HALF_UP),
                winner.orderBook.bestAsk.setScale(4, RoundingMode.HALF_UP),
                winnerTradeType)
        }
        effectivePair = effectivePair.copy(cexTradingProductId = winner.productId)

        val cexExecutionPrice = when (direction) {
            TradeDirection.DEX_SELL -> cexAsk  // vamos COMPRAR na CEX, pagamos o Ask
            TradeDirection.DEX_BUY  -> cexBid  // vamos VENDER na CEX, recebemos o Bid
        }
        val side      = direction.label
        val defaults  = pairInventory.getDefaults()

        // Spread calculado sobre preço de execução real — detecta self-arb com mid-price
        val spread = when (direction) {
            TradeDirection.DEX_SELL ->
                dexPrice.subtract(cexAsk).divide(cexAsk, 8, RoundingMode.HALF_UP)
            TradeDirection.DEX_BUY  ->
                cexBid.subtract(dexPrice).divide(dexPrice, 8, RoundingMode.HALF_UP)
        }
        if (spread <= BigDecimal.ZERO) {
            logSkipIfDue("NEG_SPREAD", "spread negativo com Bid/Ask real — sem arbitragem")
            return
        }

        refreshLiquidityIfStale()

        val ethBalance = try { pairInventory.getEthBalance() }
            catch (e: Exception) { log.warn("[{}] Falha ao ler saldo ETH: {}", pair.id, e.message); return }

        val baseBalance: BigDecimal
        val usdcBalance: BigDecimal

        when (direction) {
            TradeDirection.DEX_SELL -> {
                usdcBalance = BigDecimal.ZERO
                baseBalance = resolveBaseForSell(cexExecutionPrice) ?: return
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
            TradeDirection.DEX_SELL -> computeSellTradeSize(baseBalance, fixedTradeUsd, cexExecutionPrice, defaults)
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

        // Guard 1: tamanho máximo seguro dado o book atual (10bps)
        val maxSafeSize = pairInventory.computeMaxTradeSizeForSlippage(
            bookDepth      = bookDepth,
            direction      = direction,
            maxSlippageBps = 10,
        )
        if (maxSafeSize <= BigDecimal.ZERO) {
            logSkipIfDue("NO_LIQUIDITY", "book sem liquidez dentro de 10bps")
            return
        }
        val effectiveTradeSizeBase = tradeSizeBase.min(maxSafeSize)

        // Guard 2: VWAP estimado — preço real que será pago/recebido
        val expectedFillPrice = computeExpectedFillPrice(bookDepth, direction, effectiveTradeSizeBase)
            ?: run {
                logSkipIfDue(
                    "THIN_BOOK",
                    "book insuficiente para ${effectiveTradeSizeBase.setScale(4)} ${pair.baseToken.symbol}",
                )
                return
            }

        // Spread recalculado com VWAP real — detecta self-arb que best ask não captura
        val spreadWithVwap = when (direction) {
            TradeDirection.DEX_SELL ->
                dexPrice.subtract(expectedFillPrice).divide(expectedFillPrice, 8, RoundingMode.HALF_UP)
            TradeDirection.DEX_BUY  ->
                expectedFillPrice.subtract(dexPrice).divide(dexPrice, 8, RoundingMode.HALF_UP)
        }
        if (spreadWithVwap <= BigDecimal.ZERO) {
            logSkipIfDue("NEG_SPREAD_VWAP", "spread negativo após VWAP — self-arb detectado")
            return
        }

        val tradeSizeUsd = when (direction) {
            TradeDirection.DEX_BUY  -> effectiveTradeSizeBase.multiply(dexPrice)
            TradeDirection.DEX_SELL -> effectiveTradeSizeBase.multiply(cexExecutionPrice)
        }.setScale(4, RoundingMode.HALF_UP)

        // Gas é pago em ETH na Base L2 — usar preço ETH, não preço do token base
        val ethPriceUsd = resolveEthPriceForGas(cexMidPrice) ?: return
        val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(currentGasPriceWei()))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(ethPriceUsd).setScale(4, RoundingMode.HALF_UP)

        val poolFeePct = BigDecimal(effectivePair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val cexFeeUsd  = cexFeeProvider.getTakerFeeRate(effectiveCexClient.exchangeId()).multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        // ─── Funding Rate Guard (apenas para trades PERP) ────────────────────────
        // DEX_SELL → posição LONG na CEX → paga funding quando fundingRate > 0
        // DEX_BUY  → posição SHORT na CEX → paga funding quando fundingRate < 0
        val fundingRate: BigDecimal? = if (winnerTradeType == CexTradeType.PERP) {
            fundingRateService.getLatestFundingRate(effectiveCexClient.exchangeId(), winner.productId)
        } else null

        val isFundingAdverse = when (direction) {
            TradeDirection.DEX_SELL -> (fundingRate ?: BigDecimal.ZERO) > BigDecimal.ZERO
            TradeDirection.DEX_BUY  -> (fundingRate ?: BigDecimal.ZERO) < BigDecimal.ZERO
        }

        val fundingCostUsd: BigDecimal = if (fundingRate != null && isFundingAdverse) {
            fundingRate.abs().multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        } else BigDecimal.ZERO

        if (winnerTradeType == CexTradeType.PERP && fundingRate != null && isFundingAdverse) {
            val winnerCexConfig = pair.cexCandidates.firstOrNull {
                it.exchangeId.uppercase() == effectiveCexClient.exchangeId().uppercase() &&
                it.productId == winner.productId
            }
            val maxFundingRate = winnerCexConfig?.maxFundingRatePct ?: BigDecimal("0.001")
            if (fundingRate.abs() > maxFundingRate) {
                logSkipIfDue(
                    "TOXIC_FUNDING_RATE",
                    "funding rate adverso $fundingRate supera limite $maxFundingRate " +
                    "para ${pair.id} ${direction.label} — PERP rejeitado",
                )
                return
            }
        }
        // ──────────────────────────────────────────────────────────────────────────

        val minNetProfit = pair.minNetProfitUsd ?: defaults.minNetProfitUsd
        val dynamicFloor = pairInventory.calculateDynamicMinSpread(
            tradeSizeUsd, gasCostUsd, poolFeeUsd, cexFeeUsd, pair.minNetProfitUsd, fundingCostUsd)
        if (spreadWithVwap <= dynamicFloor) { logSkipFloor(side, spreadWithVwap, dynamicFloor); return }

        val profitUsd      = spreadWithVwap.multiply(expectedFillPrice).multiply(effectiveTradeSizeBase).setScale(4, RoundingMode.HALF_UP)
        val priceImpactUsd = computePriceImpact(tradeSizeUsd, dexPrice, direction)
            .multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val netProfitUsd   = profitUsd
            .subtract(poolFeeUsd).subtract(gasCostUsd).subtract(cexFeeUsd).subtract(priceImpactUsd)
            .subtract(fundingCostUsd)
            .setScale(4, RoundingMode.HALF_UP)

        if (netProfitUsd < minNetProfit) {
            logSkipMargin(side, spreadWithVwap, profitUsd, poolFeeUsd.add(gasCostUsd).add(cexFeeUsd),
                netProfitUsd, priceImpactUsd, effectiveTradeSizeBase, cexMidPrice)
            return
        }

        val latencyMs       = System.currentTimeMillis() - start
        val expectedMetrics = TradeMetrics(
            grossProfitUsd = profitUsd.toPlainString(),
            gasCostUsd     = gasCostUsd.toPlainString(),
            netProfitUsd   = netProfitUsd.toPlainString(),
            latencyMs      = latencyMs,
        )

        // ── Guard: limite de posições PERP simultâneas ────────────────────────
        // Leitura O(1) via contador atômico em HedgedExecutionService — sem I/O.
        if (winnerTradeType == CexTradeType.PERP && hedged.openPerpCount() >= maxConcurrentPerpPositions) {
            logSkipIfDue(
                "MAX_PERP_POSITIONS",
                "limite de $maxConcurrentPerpPositions posições PERP atingido " +
                "(abertas: ${hedged.openPerpCount()}) — aguardando ExitEngine fechar posições existentes",
            )
            return
        }

        // ── Guard: margin buffer para PERP (proteção contra liquidação) ─────────
        // 1x cross leverage requer margin = tradeSizeUsd. Exigimos 2x para buffer.
        if (winnerTradeType == CexTradeType.PERP) {
            val marginRequired = tradeSizeUsd.multiply(BigDecimal.TWO)
            val snap = cexInventory.snapshot()
            if (snap != null && snap.usdBalance < marginRequired) {
                logSkipIfDue(
                    "PERP_MARGIN_BUFFER",
                    "PERP margin buffer insuficiente: USDT=${snap.usdBalance.setScale(2, RoundingMode.HALF_UP)} " +
                    "< 2× margin=${marginRequired.setScale(2, RoundingMode.HALF_UP)}",
                )
                return
            }
        }

        if (!checkCexBalance(direction, effectiveTradeSizeBase, cexAsk, winnerTradeType)) {
            log.warn("[{}] CEX sem saldo suficiente — trade pulado.", pair.id)
            return
        }

        if (!execution.checkPairTradeBalance(
                pair           = pair,
                direction      = direction,
                amount         = effectiveTradeSizeBase,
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
            // Captura patrimônio pré-trade para cálculo de equityDelta pós-hedge
            val cexSnapPre = cexInventory.snapshot()
            val portfolioValueBefore = pairInventory.cachedBaseBalance
                .multiply(cexMidPrice)
                .add(pairInventory.currentUsdcBalance())
                .add(cexSnapPre?.usdBalance ?: BigDecimal.ZERO)
                .setScale(4, RoundingMode.HALF_UP)

            val freshDexPrice = execution.withRetry("fetchDexPrice.guard[${pair.id}]") {
                poolReader.fetchDexPrice(effectivePair)
            }
            if (freshDexPrice == null) {
                log.warn("[{}] Guard: DEX price indisponível.", pair.id)
                return
            }
            val freshSpread = when (direction) {
                TradeDirection.DEX_SELL ->
                    freshDexPrice.subtract(cexAsk).divide(cexAsk, 8, RoundingMode.HALF_UP)
                TradeDirection.DEX_BUY  ->
                    cexBid.subtract(freshDexPrice).divide(freshDexPrice, 8, RoundingMode.HALF_UP)
            }
            val freshDirection = TradeDirection.from(cexMidPrice, freshDexPrice)
            if (freshDirection != direction || freshSpread <= dynamicFloor) {
                log.warn("[{}] Guard: spread expirou {}% → {}% (min={}%)", pair.id,
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    freshSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    dynamicFloor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP))
                return
            }

            log.info(objectMapper.writeValueAsString(TradeEvent(
                event   = "TRADE_DISPATCHING",
                stage   = "STRATEGY[HEDGE]",
                pair    = pair.id,
                side    = side,
                sizeBase = effectiveTradeSizeBase.setScale(6, RoundingMode.HALF_UP).toPlainString(),
                metrics = expectedMetrics,
                context = TradeContext(
                    wallet            = "Bot",
                    ethBalanceBefore  = if (pair.baseIsNativeEth) baseBalance.toPlainString() else ethBalance.toPlainString(),
                    usdcBalanceBefore = if (direction == TradeDirection.DEX_BUY) usdcBalance.toPlainString()
                                        else pairInventory.currentUsdcBalance().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    usdcAllowance     = "N/A",
                    dexPrice          = freshDexPrice.toPlainString(),
                    poolFee           = effectivePair.poolFee,
                    poolTickSpacing   = effectivePair.poolTickSpacing,
                ),
            )))

            // ── Shadow Mode guard ─────────────────────────────────────────────────
            // Agora persiste uma posição "fantasma" (SHADOW_OPEN) no hedge_journal.
            // Permite que o ExitEngine simule a saída e valide a estratégia de ponta a ponta.
            if (toggleService?.isExecutionEnabled == false) {
                hedged.recordShadowEntry(
                    pair              = effectivePair,
                    direction         = direction,
                    amount            = effectiveTradeSizeBase,
                    dexPrice          = freshDexPrice,
                    expectedFillPrice = expectedFillPrice,
                    expectedMetrics   = expectedMetrics,
                    tradeType         = winnerTradeType,
                    exchangeId        = effectiveCexClient.exchangeId()
                )
                metrics.recordShadowOpportunity(pair.id)
                lastTradeTime = System.currentTimeMillis()
                return
            }

            metrics.recordTrade(latencyMs)
            lastTradeTime = System.currentTimeMillis()

            val hedgeResult = try {
                hedged.executePairHedgedTrade(
                    pair              = effectivePair,
                    direction         = direction,
                    amount            = effectiveTradeSizeBase,
                    dexPrice          = freshDexPrice,
                    cexAsk            = cexAsk,
                    cexBid            = cexBid,
                    expectedFillPrice = expectedFillPrice,
                    expectedMetrics   = expectedMetrics,
                    cexOverride       = effectiveCexClient,
                    tradeType         = winnerTradeType,
                )
            } catch (e: Exception) {
                log.error(objectMapper.writeValueAsString(TradeEvent(
                    event = "TRADE_REVERT", stage = "HEDGE_DISPATCH",
                    pair = pair.id, side = side,
                    sizeBase = effectiveTradeSizeBase.toPlainString(),
                    error = TradeError(reason = e.message ?: "Unknown Error"),
                )))
                if (direction == TradeDirection.DEX_SELL) sellReverts++ else buyReverts++
                checkKillSwitch(direction)
                return
            }

            when {
                hedgeResult.success && !hedgeResult.splitFill -> {
                    if (direction == TradeDirection.DEX_SELL) sellReverts = 0 else buyReverts = 0
                    // Acumula P&L de sessão para o kill-switch de perda (atomic para thread-safety)
                    val tradePnl = hedgeResult.netProfitUsd ?: BigDecimal.ZERO
                    sessionNetPnl.updateAndGet { it.add(tradePnl) }
                    sessionPnlAggregator?.addPnl(tradePnl)
                    pairInventory.refreshBalances()
                    log.info("[{}] lockedSpread={}%  net=\${}  cexOrder={}",
                        pair.id, hedgeResult.lockedSpreadPct,
                        hedgeResult.netProfitUsd, hedgeResult.cexOrderId)

                    val cexSnap    = cexInventory.snapshot()
                    val dexBaseUsd = pairInventory.cachedBaseBalance.multiply(cexMidPrice)
                        .setScale(2, RoundingMode.HALF_UP)
                    val dexUsdc    = pairInventory.currentUsdcBalance().setScale(2, RoundingMode.HALF_UP)
                    val cexUsdc    = cexSnap?.usdBalance?.setScale(2, RoundingMode.HALF_UP) ?: BigDecimal.ZERO
                    val dexUsd     = dexBaseUsd.add(dexUsdc)
                    val totalUsd   = dexUsd.add(cexUsdc)

                    // equityDelta: variação real de patrimônio pós-trade vs pré-trade
                    val equityDelta = totalUsd.subtract(portfolioValueBefore)
                    recordAndCheckPnlDivergence(hedgeResult.netProfitUsd, equityDelta)

                    val gainPct = if (totalUsd > BigDecimal.ZERO)
                        hedgeResult.netProfitUsd
                            .divide(totalUsd, 6, RoundingMode.HALF_UP)
                            .multiply(BigDecimal("100"))
                            .setScale(4, RoundingMode.HALF_UP)
                    else null

                    telegram.sendTradeNotification(
                        side     = "HEDGE_SUCCESS[${pair.id}/${direction.label}]",
                        amount   = effectiveTradeSizeBase.multiply(cexMidPrice).setScale(2, RoundingMode.HALF_UP),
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
                    if (direction == TradeDirection.DEX_SELL) sellReverts++ else buyReverts++
                    checkKillSwitch(direction)
                }
            }
        } finally {
            if (usdcReserved) pairInventory.releaseUsdc(usdcToReserve)
        }
    }

    // ─── Template methods — substituídos por AltArbEngine para pares ERC-20 ───

    /**
     * Resolve o saldo base disponível para a direção DEX_SELL.
     * ETH nativo: lê da carteira descontando gas reserve. Retorna null para sinalizar skip.
     * Substituído em [AltArbEngine] para pares ERC-20 (posição sintética).
     */
    protected open fun resolveBaseForSell(cexExecutionPrice: BigDecimal): BigDecimal? {
        val b = try { pairInventory.getBaseBalance() }
            catch (e: Exception) {
                log.warn("[{}] Falha ao ler saldo {}: {}", pair.id, pair.baseToken.symbol, e.message)
                return null
            }
        if (b <= BigDecimal.ZERO) {
            val minStr = pair.tradeSizeUsd
                ?.divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.UP)
                ?.let { " (mín: ~${it.stripTrailingZeros().toPlainString()} ${pair.baseToken.symbol} ≈ \$${pair.tradeSizeUsd!!.setScale(2, RoundingMode.HALF_UP)})" }
                ?: ""
            logStatusIfDue("DEX sem ${pair.baseToken.symbol} — saldo: ${b.setScale(6, RoundingMode.DOWN)}$minStr")
            return null
        }
        return b
    }

    /**
     * Calcula o tamanho do trade para a direção DEX_SELL.
     * ETH nativo: dimensionado com base no saldo da carteira (baseBalance).
     * Substituído em [AltArbEngine] para pares ERC-20 (dimensionado via saldo CEX).
     */
    protected open fun computeSellTradeSize(
        baseBalance:       BigDecimal,
        fixedTradeUsd:     BigDecimal?,
        cexExecutionPrice: BigDecimal,
        defaults:          ArbitrageDefaults,
    ): BigDecimal = if (fixedTradeUsd != null)
        fixedTradeUsd.divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN).min(baseBalance)
    else
        baseBalance.multiply(defaults.tradeSizeFactor).setScale(pair.baseToken.decimals, RoundingMode.DOWN)

    /**
     * Resolve o preço ETH/USD para o cálculo de custo de gas.
     * ETH nativo: o preço CEX mid-price já é o preço ETH. Retorna null para sinalizar skip.
     * Substituído em [AltArbEngine] para pares ERC-20 (busca ETH-USDT separadamente).
     */
    protected open fun resolveEthPriceForGas(cexMidPrice: BigDecimal): BigDecimal? = cexMidPrice

    // ─── Helpers privados ─────────────────────────────────────────────────────

    /**
     * Calcula o preço médio ponderado (VWAP) esperado dado o book e o tamanho do trade.
     * Retorna null se o book não tem liquidez suficiente para preencher [tradeSizeBase].
     */
    private fun computeExpectedFillPrice(
        bookDepth:     OrderBookDepth,
        direction:     TradeDirection,
        tradeSizeBase: BigDecimal,
    ): BigDecimal? {
        val levels = when (direction) {
            TradeDirection.DEX_SELL -> bookDepth.asks  // compra na CEX
            TradeDirection.DEX_BUY  -> bookDepth.bids  // vende na CEX
        }

        var remaining  = tradeSizeBase
        var totalCost  = BigDecimal.ZERO

        for (level in levels) {
            if (remaining <= BigDecimal.ZERO) break
            val filled = remaining.min(level.quantity)
            totalCost  = totalCost.add(filled.multiply(level.price))
            remaining  = remaining.subtract(filled)
        }

        if (remaining > BigDecimal.ZERO) return null  // book insuficiente

        return totalCost.divide(tradeSizeBase, 8, RoundingMode.HALF_UP)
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
        val priceImpactFloor = pair.priceImpactEstPct ?: DEFAULT_PRICE_IMPACT_EST_PCT
        val liquidity = cachedLiquidity
        if (liquidity == null || liquidity == BigInteger.ZERO) return priceImpactFloor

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

            if (vReserve <= BigDecimal.ZERO) return priceImpactFloor

            amountInRaw.divide(vReserve, 8, RoundingMode.HALF_UP)
                .max(priceImpactFloor)
                .min(BigDecimal.ONE)
        } catch (e: Exception) {
            log.debug("[{}] computePriceImpact falhou: {}", pair.id, e.message)
            priceImpactFloor
        }
    }

    /**
     * Registra P&L reportado, compara com variação real de patrimônio ([equityDelta])
     * e verifica se o acumulado na janela é negativo.
     *
     * Loga PNL_DIVERGENCE quando reportedPnl e equityDelta divergem em mais de 50%
     * — sinal de self-arbitrage ou erro de precificação não capturado pelo detectSelfArbitrage.
     * Ativa cooldown se o P&L acumulado for negativo ao final da janela.
     */
    private fun recordAndCheckPnlDivergence(reportedPnl: BigDecimal, equityDelta: BigDecimal) {
        sessionReportedPnl       = sessionReportedPnl.add(reportedPnl)
        sessionRealPnlCheckCount++

        // Compara P&L reportado vs variação real de patrimônio
        val divergence    = reportedPnl.subtract(equityDelta).abs()
        val divergencePct = if (reportedPnl.abs() > BigDecimal.ZERO)
            divergence.divide(reportedPnl.abs(), 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal("100"))
        else BigDecimal.ZERO

        if (divergencePct > BigDecimal("50")) {
            log.warn(
                "[{}] PNL_DIVERGENCE — reportado=\${} real=\${} divergência={}%",
                pair.id,
                reportedPnl.setScale(4, RoundingMode.HALF_UP),
                equityDelta.setScale(4, RoundingMode.HALF_UP),
                divergencePct.setScale(2, RoundingMode.HALF_UP),
            )
        }

        if (sessionRealPnlCheckCount % REAL_PNL_CHECK_WINDOW == 0) {
            if (sessionReportedPnl < BigDecimal.ZERO) {
                log.error(
                    "[{}] REAL_PNL_NEGATIVE — {} trades, P&L acumulado={}. Ativando cooldown.",
                    pair.id, sessionRealPnlCheckCount,
                    sessionReportedPnl.setScale(4, RoundingMode.HALF_UP),
                )
                cooldownUntil = System.currentTimeMillis() + cooldownMin * 60_000L
            }
            sessionReportedPnl       = BigDecimal.ZERO
            sessionRealPnlCheckCount = 0
        }
    }

    private fun checkKillSwitch(direction: TradeDirection) {
        val reverts = if (direction == TradeDirection.DEX_SELL) sellReverts else buyReverts
        if (reverts >= maxReverts) {
            val until = System.currentTimeMillis() + cooldownMin * 60_000L
            if (direction == TradeDirection.DEX_SELL) {
                sellCooldownUntil = until
                sellReverts = 0
            } else {
                buyCooldownUntil = until
                buyReverts = 0
            }
            log.warn("[{}] COOLDOWN[{}]: {} falhas consecutivas. Pausando {} min.",
                pair.id, direction.label, reverts, cooldownMin)
        } else if (reverts >= 3) {
            log.warn("[{}] {} falhas consecutivas [{}] — verifique slippage.",
                pair.id, reverts, direction.label)
        }
    }

    private fun checkCexBalance(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexAsk: BigDecimal,
        tradeType: CexTradeType = CexTradeType.SPOT,
    ): Boolean {
        val now = System.currentTimeMillis()
        // Refresh de cache por direção com throttle temporal.
        // PERP DEX_BUY não precisa de saldo base, mas ainda refresca USDT (30s TTL).
        when {
            direction == TradeDirection.DEX_SELL || tradeType == CexTradeType.PERP -> {
                if (now - lastCexQuoteRefreshMs > 30_000L) {
                    cexInventory.refreshBalances()
                    lastCexQuoteRefreshMs = now
                }
            }
            direction == TradeDirection.DEX_BUY -> {
                if (now - lastCexQuoteRefreshMs > 30_000L) {
                    cexInventory.refreshBalances()
                    lastCexQuoteRefreshMs = now
                }
                if (now - lastCexBaseRefreshMs > 60_000L) {
                    cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                    lastCexBaseRefreshMs = now
                }
                // Garante saldo base no cache para validação SPOT
                if (cexInventory.getBaseBalance(pair.baseToken.symbol) == null) {
                    cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                }
            }
        }
        return cexInventory.hasAdequateBalance(
            direction          = direction,
            tradeType          = tradeType,
            tradeSizeBase      = tradeSizeBase,
            cexAsk             = cexAsk,
            bufferMultiplier   = pair.cexBalanceBufferPct ?: DEFAULT_CEX_BALANCE_BUFFER,
            minCexQuoteReserve = pair.minCexQuoteReserve,
            minCexBaseReserve  = pair.minCexBaseReserve,
            baseSymbol         = pair.baseToken.symbol,
        )
    }

    protected fun logStatusIfDue(message: String) {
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
    protected fun logSkipIfDue(reason: String, detail: String) {
        if (!loggingConfig.skipLogsEnabled) return
        val now = System.currentTimeMillis()
        val last = lastSkipLogTimes[reason] ?: 0L
        if (now - last < loggingConfig.skipLogIntervalMs) return
        lastSkipLogTimes[reason] = now
        log.info("SKIP[{}][{}]  {}", reason, pair.id, detail)
    }
}
