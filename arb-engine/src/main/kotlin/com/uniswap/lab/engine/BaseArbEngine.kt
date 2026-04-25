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
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.domain.dex.PoolPriceOffer
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexRouter
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.core.service.TradingStateManager
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Superclasse abstrata do motor de arbitragem hedge delta-neutro.
 *
 * Contém o hot-path completo de avaliação de oportunidade (spread, gas, VWAP, guards)
 * e expõe três **Template Method hooks** que permitem subclasses especializadas
 * isolarem a lógica de cada modelo de execução:
 *
 * | Hook | Propósito |
 * |---|---|
 * | [resolveMarginCosts] | Calcula custo de margem/funding; PERP retorna funding rate; SPOT retorna zero. |
 * | [evaluatePositionLimits] | Valida limite de posições simultâneas; PERP verifica `openPerpCount`. |
 * | [calculateRequiredLeverageBalance] | Valida buffer de margem; PERP exige configurável× nocional em USDT. |
 *
 * Subclasses concretas:
 * - [ArbEngine] — motor SPOT para pares nativos ETH/USDC (implementação histórica, defaults no-op)
 * - [PerpArbEngine] — motor de contratos perpétuos com lógica de margem isolada
 *
 * NÃO é um @Service Spring — instanciado programaticamente pelo
 * [com.uniswap.lab.app.config.PairEngineConfig] a partir do YAML.
 */
abstract class BaseArbEngine(
    val pair:                    PairConfig,
    private val execution:       ExecutionService,
    private val poolReader:      PoolStateReader,
    /** Registry de adapters DEX — roteia preço, liquidez e saldo por protocolo. */
    private val dexRegistry:     DexAdapterRegistry,
    protected val hedged:        HedgedExecutionService,
    protected val pairInventory: PairInventoryService,
    protected val cexInventory:  CexInventoryService,
    protected val priceFeed:     OkxPriceFeed,
    private val dexFeed:         UniswapDexPriceFeed,
    private val metrics:         ArbitrageMetrics,
    private val alertNotifier: AlertNotifier,
    private val objectMapper:    ObjectMapper,
    private val maxReverts:              Int        = 5,
    private val cooldownMin:             Long       = 5L,
    private val cexFeeProvider:          CexFeeProvider,
    private val cooldownBetweenTradesMs: Long       = 3_000L,
    private val gasPriceGwei:            Double     = 0.1,
    private val loggingConfig:           ArbitrageLoggingConfig = ArbitrageLoggingConfig(),
    private val cexRegistry:             CexClientRegistry,
    protected val fundingRateService:    CexFundingRateService,
    private val dailyLossLimitUsd:       BigDecimal? = null,
    protected val maxConcurrentPerpPositions: Int = 5,
    private val gasPriceOracle:          com.uniswap.lab.core.blockchain.GasPriceOracle,
    private val sessionPnlAggregator:    SessionPnlAggregator? = null,
    private val toggleService:           TradingModeToggleService? = null,
    private val tradingStateManager:     TradingStateManager? = null,
) {
    private val log = LoggerFactory.getLogger(this::class.java)

    @Volatile private var lastTradeTime          = 0L
    @Volatile private var lastSkipLogTime        = 0L
    @Volatile private var lastFloorLogTime       = 0L
    @Volatile private var lastStatusLogTime      = 0L
    @Volatile private var sellReverts            = 0
    @Volatile private var buyReverts             = 0
    @Volatile private var sellCooldownUntil      = 0L
    @Volatile private var buyCooldownUntil       = 0L
    @Volatile private var cooldownUntil          = 0L
    @Volatile protected var lastCexBaseRefreshMs  = 0L
    @Volatile protected var lastCexQuoteRefreshMs = 0L

    @Volatile private var sessionReportedPnl         = BigDecimal.ZERO
    @Volatile private var sessionRealPnlCheckCount   = 0
    private val REAL_PNL_CHECK_WINDOW                = 3

    private val sessionNetPnl = java.util.concurrent.atomic.AtomicReference(BigDecimal.ZERO)

    private val lastSkipLogTimes = ConcurrentHashMap<String, Long>()

    @Volatile private var cachedLiquidity:      BigInteger? = null
    @Volatile private var liquidityFetchedAtMs: Long        = 0L

    // Cache do preço DEX obtido via RPC (fallback quando WebSocket está stale).
    // Evita um eth_call getSlot0 por tick em pools de baixa atividade on-chain.
    @Volatile private var cachedRpcDexPrice:      BigDecimal? = null
    @Volatile private var rpcDexPriceFetchedAtMs: Long        = 0L

    private val fallbackGasPrice: BigInteger =
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()

    private fun currentGasPriceWei(): BigInteger = try {
        gasPriceOracle.fetchEip1559Params().effectiveGasPriceWei
    } catch (e: Exception) {
        fallbackGasPrice
    }

    companion object {
        private val GAS_ESTIMATE = ExecutionService.GAS_ESTIMATE
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        // 60s: liquidez em-range muda apenas em mint/burn de LP (eventos raros e
        // detectáveis em ~15s via block polling). O cache anterior de 30s deixava
        // 50% do custo em mesas, sem ganho de precisão para sizing de arbitragem.
        private const val LIQUIDITY_TTL_MS      = 60_000L
        // Tempo máximo de reuso do preço DEX obtido via RPC (fallback quando WebSocket
        // stale). 60s: preço on-chain só muda a cada bloco (~2s), mas o fallback é
        // usado apenas para sizing/guard — não para execução. O WebSocket DEX continua
        // sendo a fonte primária em pares V4 ativos.
        private const val RPC_DEX_PRICE_TTL_MS = 60_000L

        val DEFAULT_CEX_BALANCE_BUFFER = BigDecimal("1.005")

        val DEFAULT_PRICE_IMPACT_EST_PCT = BigDecimal("0.0005")

        private val CEX_ROUTER = BestBookCexRouter()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Routing DEX por protocolo
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Busca o preço DEX roteando para o adapter correto por [PairConfig.dexProtocol].
     * V4 usa [PoolStateReader] diretamente; outros protocolos usam [DexAdapterRegistry].
     */
    private fun fetchDexPriceForPair(targetPair: PairConfig): BigDecimal? =
        if (targetPair.dexProtocol == DexProtocol.UNISWAP_V4) poolReader.fetchDexPrice(targetPair)
        else dexRegistry.forPair(targetPair).fetchPrice(targetPair)

    /**
     * Busca todas as pools ativas para SOR, roteando por protocolo.
     */
    private fun fetchAllActivePricesForPair(targetPair: PairConfig) =
        if (targetPair.dexProtocol == DexProtocol.UNISWAP_V4)
            poolReader.fetchAllActivePrices(targetPair).map {
                com.uniswap.lab.domain.dex.PoolPriceOffer(it.feeTier, it.tickSpacing, it.price)
            }
        else dexRegistry.forPair(targetPair).fetchAllActivePrices(targetPair)

    /**
     * Verifica saldo pré-trade roteando por protocolo.
     */
    private fun checkDexBalance(
        targetPair:     PairConfig,
        direction:      TradeDirection,
        amount:         BigDecimal,
        dexPrice:       BigDecimal,
        ethBalance:     BigDecimal,
        preloadedBase:  BigDecimal? = null,
        preloadedQuote: BigDecimal? = null,
    ): Boolean =
        if (targetPair.dexProtocol == DexProtocol.UNISWAP_V4)
            execution.checkPairTradeBalance(targetPair, direction, amount, dexPrice,
                ethBalance, preloadedBase, preloadedQuote)
        else dexRegistry.forPair(targetPair).checkBalance(targetPair, direction, amount,
            dexPrice, ethBalance, preloadedBase, preloadedQuote)

    /**
     * Busca liquidez da pool roteando por protocolo.
     */
    private fun fetchPoolLiquidityForPair(targetPair: PairConfig): BigInteger? =
        if (targetPair.dexProtocol == DexProtocol.UNISWAP_V4) poolReader.fetchPoolLiquidity(targetPair)
        else dexRegistry.forPair(targetPair).fetchLiquidity(targetPair)

    // ─────────────────────────────────────────────────────────────────────────
    // Template Method hooks — sobrescritos pelas subclasses especializadas
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Resultado do cálculo de custo de margem/funding.
     *
     * @param costUsd    Custo adicional em USD a ser incluído no P&L (ex: funding rate PERP).
     *                   Retorna [BigDecimal.ZERO] para SPOT.
     * @param skipReason Se não-null, o trade deve ser abortado com este motivo de log
     *                   (ex: funding rate adverso acima do limite configurado).
     */
    data class MarginCostResult(
        val costUsd: BigDecimal,
        val skipReason: String?,
    )

    /**
     * Calcula custos de margem adicionais e valida limites de funding.
     *
     * Chamado ANTES do cálculo do `dynamicFloor` e do `netProfitUsd` para que
     * o custo seja corretamente incluído na avaliação de lucratividade.
     *
     * Implementação padrão (SPOT): retorna custo zero sem skip.
     *
     * @param exchangeId  Exchange vencedora do SOR (ex: "OKX", "BINANCE")
     * @param productId   Produto do contrato (ex: "ETH-USDT-SWAP")
     * @param direction   Direção do trade
     * @param tradeSizeUsd Valor nocional do trade em USD
     * @return [MarginCostResult] com custo e, opcionalmente, motivo de skip
     */
    protected open fun resolveMarginCosts(
        exchangeId: String,
        productId: String,
        direction: TradeDirection,
        tradeSizeUsd: BigDecimal,
        defaults: ArbitrageDefaults,
    ): MarginCostResult = MarginCostResult(costUsd = BigDecimal.ZERO, skipReason = null)

    /**
     * Avalia se o limite de posições simultâneas foi atingido.
     *
     * Leitura O(1) — não faz I/O. Implementação padrão (SPOT): sem limite (retorna null).
     *
     * @return Motivo de skip se o limite foi atingido; null para continuar.
     */
    protected open fun evaluatePositionLimits(): String? = null

    /**
     * Verifica se o buffer de margem/alavancagem necessário está disponível.
     *
     * Implementação padrão (SPOT): sem verificação (retorna null).
     *
     * @param tradeSizeUsd Valor nocional do trade em USD
     * @param leverage     Alavancagem cross margin do par no exchange selecionado pelo SOR.
     *                     PERP divide o nocional por este valor para calcular margem real.
     * @return Motivo de skip se margem insuficiente; null para continuar.
     */
    protected open fun calculateRequiredLeverageBalance(tradeSizeUsd: BigDecimal, leverage: Int = 1): String? = null

    /**
     * Hook de risco "soft" — avaliado **antes** de abrir nova posição PERP, **após**
     * todos os checks econômicos (spread, fees, funding, position limits, leverage buffer).
     *
     * Diferença para [calculateRequiredLeverageBalance]:
     *  - [calculateRequiredLeverageBalance] valida disponibilidade absoluta de USDT no momento.
     *  - [evaluateRiskGuards] valida saúde holística da conta (margin ratio, equity drawdown).
     *
     * Sobrescrito por [PerpArbEngine] para consultar
     * [com.uniswap.lab.core.risk.PerpMarginHealthCheck.canOpenNewPosition] (Onda 2 — leverage 2x).
     *
     * Implementação padrão (SPOT): sem verificação (retorna null).
     *
     * Invariante (inv.20): exits NUNCA são bloqueados — apenas entradas novas.
     * Esta lógica só é chamada no caminho de abertura de posição.
     */
    protected open fun evaluateRiskGuards(): String? = null

    /**
     * Resolve o saldo base disponível para a direção DEX_SELL.
     *
     * ETH nativo: retorna o saldo ETH via [PairInventoryService.getBaseBalance].
     * ERC-20 ([AltArbEngine]): retorna [BigDecimal.ZERO] (posição sintética).
     * PERP: pode retornar [BigDecimal.ZERO] dependendo da arquitetura de colateral.
     *
     * @return saldo base, ou null para sinalizar skip da avaliação.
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

    // ─────────────────────────────────────────────────────────────────────────
    // Hot-path principal
    // ─────────────────────────────────────────────────────────────────────────

    fun evaluate() {
        // Circuit breaker de capacidade: OTIMIZAÇÃO de infra, não é o único guard de risco.
        // Quando todas as vagas de posições PERP estão ocupadas, aborta ANTES de qualquer
        // chamada RPC ou CEX API, economizando cota (RPC limits, rate limits, CPU).
        // O guard definitivo de risco financeiro é evaluatePositionLimits() mais abaixo —
        // ele checa o contador atômico ao vivo e é a única fonte de verdade para limites.
        if (tradingStateManager?.isEntryPaused() == true) {
            log.debug("[CIRCUIT-BREAKER][{}] Vagas PERP esgotadas — evaluate() abortado antes de I/O.", pair.id)
            return
        }

        if (hedged.isShuttingDown()) return

        val now = System.currentTimeMillis()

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
                cooldownUntil = Long.MAX_VALUE / 2
            }
            return
        }

        if (now < cooldownUntil) return
        if (now - lastTradeTime < cooldownBetweenTradesMs) return

        val cexCandidates = pair.cexCandidates.mapNotNull { cexConfig ->
            if (cexConfig.tradeType == CexTradeType.PERP && toggleService?.isPerpEnabled == false) return@mapNotNull null
            if (cexConfig.tradeType == CexTradeType.SPOT && toggleService?.isSpotEnabled == false) return@mapNotNull null
            val client = cexRegistry.getClient(cexConfig.exchangeId) ?: return@mapNotNull null
            val book = cexRegistry.getBook(cexConfig.exchangeId, cexConfig.productId)
                ?: runCatching { client.getOrderBookDepth(cexConfig.productId, levels = 10) }.getOrNull()
                ?: return@mapNotNull null
            if (book.bestBid <= BigDecimal.ZERO || book.bestAsk <= BigDecimal.ZERO) return@mapNotNull null
            CexRouter.CexCandidate(client, cexConfig.productId, book, cexConfig.tradeType, cexConfig.leverage)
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
        var bookDepth = cexCandidates.first().orderBook
        var cexBid = bookDepth.bestBid
        var cexAsk = bookDepth.bestAsk
        val cexMidPrice = cexBid.add(cexAsk).divide(BigDecimal.TWO, 8, RoundingMode.HALF_UP)

        val start = System.currentTimeMillis()

        var effectivePair: PairConfig = pair
        val dexPrice: BigDecimal
        val direction: TradeDirection
        var dexPriceFromRpc = false

        if (pair.multiFeeEnabled) {
            val poolOffers = fetchAllActivePricesForPair(pair)
            if (poolOffers.isEmpty()) {
                logSkipIfDue("NO_DEX_PRICE", "nenhuma pool V4 ativa — multi-fee SOR vazio para ${pair.id}")
                return
            }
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
            // dexPriceFromRpc=true quando WebSocket está stale e o preço veio de eth_call
            // getSlot0. Nesse caso, o shadow path reutiliza o mesmo valor sem novo RPC.
            val wsDexPrice = dexFeed.latestPriceFor(pair)
            dexPrice = wsDexPrice ?: fetchRpcDexPriceCached()
                ?: run { logSkipIfDue("NO_DEX_PRICE", "preço DEX indisponível — sem dado WebSocket nem RPC"); return }
            dexPriceFromRpc = wsDexPrice == null
            direction = TradeDirection.from(cexMidPrice, dexPrice)
        }

        // ── Guard de sanidade: rejeita preço DEX com ratio > 10× ou < 0.1× do CEX ──────────
        // Protege contra sqrtPriceX96 corrompido (pool vazia, pool ID errado, tick no limite)
        // que gera valores astronômicos capaz de causar overflow em NUMERIC(18,8) do banco.
        // A segunda linha de defesa após o teto absoluto em UniswapDexPriceFeed.
        run {
            val ratio = dexPrice.divide(cexMidPrice, 8, RoundingMode.HALF_UP)
            if (ratio > BigDecimal.TEN || ratio < BigDecimal("0.1")) {
                log.warn("[{}] SKIP[DEX_PRICE_SANITY] Preço DEX suspeito: {} (CEX mid={}; ratio={}×) — descartado.",
                    pair.id, dexPrice.toPlainString(),
                    cexMidPrice.setScale(4, RoundingMode.HALF_UP),
                    ratio.setScale(4, RoundingMode.HALF_UP))
                return
            }
        }

        val directionCooldown = if (direction == TradeDirection.DEX_SELL) sellCooldownUntil else buyCooldownUntil
        if (now < directionCooldown) return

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
            TradeDirection.DEX_SELL -> cexAsk
            TradeDirection.DEX_BUY  -> cexBid
        }
        val side      = direction.label
        val defaults  = pairInventory.getDefaults()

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
                val isShadowMode = toggleService?.isExecutionEnabled == false
                usdcBalance = if (isShadowMode) {
                    // Shadow: saldo fictício — simula o tamanho de trade configurado sem exigir
                    // USDC real na carteira DEX. Espelha o comportamento de DEX_SELL sintético
                    // (PerpArbEngine/AltArbEngine retornam ZERO para baseBalance sem bloquear).
                    pair.tradeSizeUsd ?: cexInventory.snapshot()?.usdBalance ?: BigDecimal("1000")
                } else {
                    pairInventory.currentUsdcBalance()
                }
                if (!isShadowMode && usdcBalance < pair.minQuoteToBuy) {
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

        val maxSafeSize = pairInventory.computeMaxTradeSizeForSlippage(
            bookDepth      = bookDepth,
            direction      = direction,
            maxSlippageBps = pair.maxBookSlippageBps,
        )
        if (maxSafeSize <= BigDecimal.ZERO) {
            logSkipIfDue("NO_LIQUIDITY", "book sem liquidez dentro de ${pair.maxBookSlippageBps}bps")
            return
        }
        // Self-arb guard: agredir mais que selfArbBookDepthRatio da liquidez dentro do
        // limite de slippage caracteriza mover o próprio book contra si mesmo.
        val selfArbLimit = maxSafeSize.multiply(pair.selfArbBookDepthRatio)
        if (tradeSizeBase > selfArbLimit) {
            logSkipIfDue(
                "SELF_ARB_RISK",
                "trade planejado ${tradeSizeBase.setScale(4, RoundingMode.HALF_UP)} excede " +
                "${pair.selfArbBookDepthRatio.multiply(BigDecimal("100")).setScale(0, RoundingMode.HALF_UP)}% " +
                "da liquidez ${maxSafeSize.setScale(4, RoundingMode.HALF_UP)} dentro de ${pair.maxBookSlippageBps}bps",
            )
            return
        }
        val effectiveTradeSizeBase = tradeSizeBase.min(maxSafeSize)

        val expectedFillPrice = computeExpectedFillPrice(bookDepth, direction, effectiveTradeSizeBase)
            ?: run {
                logSkipIfDue(
                    "THIN_BOOK",
                    "book insuficiente para ${effectiveTradeSizeBase.setScale(4)} ${pair.baseToken.symbol}",
                )
                return
            }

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

        val ethPriceUsd = resolveEthPriceForGas(cexMidPrice) ?: return
        val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(currentGasPriceWei()))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(ethPriceUsd).setScale(4, RoundingMode.HALF_UP)

        val poolFeePct = BigDecimal(effectivePair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val cexFeeUsd  = cexFeeProvider.getTakerFeeRate(effectiveCexClient.exchangeId()).multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)

        // ─── Hook: custo de margem (ex.: funding rate para PERP) ─────────────────
        // resolveMarginCosts() é sobrescrito por PerpArbEngine para calcular o custo
        // de funding e validar se está dentro do limite configurado (maxFundingRatePct).
        // Para ArbEngine (SPOT), retorna zero e sem skip.
        val marginResult = resolveMarginCosts(
            exchangeId   = effectiveCexClient.exchangeId(),
            productId    = winner.productId,
            direction    = direction,
            tradeSizeUsd = tradeSizeUsd,
            defaults     = defaults,
        )
        marginResult.skipReason?.let { reason ->
            logSkipIfDue("TOXIC_FUNDING_RATE", reason)
            return
        }
        val fundingCostUsd = marginResult.costUsd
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

        // ─── Hook: limite de posições simultâneas ────────────────────────────────
        // evaluatePositionLimits() é sobrescrito por PerpArbEngine para verificar o
        // contador atômico openPerpCount — sem I/O, O(1).
        // Para ArbEngine (SPOT), retorna null (sem limite).
        // Bloqueia shadow mode — é um limite estrutural de risco, não de capital.
        evaluatePositionLimits()?.let { reason ->
            logSkipIfDue("MAX_PERP_POSITIONS", reason)
            return
        }

        // ─── Hook: buffer de margem/alavancagem ──────────────────────────────────
        // calculateRequiredLeverageBalance() é sobrescrito por PerpArbEngine para
        // validar o buffer configurável× USDT (proteção contra liquidação).
        // Para ArbEngine (SPOT), retorna null (sem requisito de leverage).
        //
        // Em shadow mode bypassed — a simulação assume que capital existe.
        // Em execução real verifica aqui (antes de qualquer RPC) para evitar
        // chamadas desnecessárias quando margem é insuficiente.
        if (toggleService?.isExecutionEnabled != false) {
            calculateRequiredLeverageBalance(tradeSizeUsd, winner.leverage)?.let { reason ->
                logSkipIfDue("PERP_MARGIN_BUFFER", reason)
                return
            }
        }

        // ─── Hook: trava de risco baseada em saúde da conta CEX (Onda 2 — leverage 2x) ──
        // evaluateRiskGuards() é sobrescrito por PerpArbEngine para consultar o
        // PerpMarginHealthCheck (margin ratio < 0.30, stale snapshot, ou grace esgotado →
        // bloqueio de novas entradas). Para ArbEngine (SPOT), retorna null.
        //
        // Aplicado **mesmo em shadow mode**: queremos que o backtest sintético reflita
        // o gate de risco real para evitar viés otimista em métricas de P&L teórico.
        evaluateRiskGuards()?.let { reason ->
            logSkipIfDue("MARGIN_HEALTH", reason)
            return
        }

        // ── Shadow Mode — caminho independente ─────────────────────────────────────
        // Bypassa checkCexBalance, checkPairTradeBalance e reserveUsdc.
        // Usa freshDexPrice próprio para auditar a oportunidade sem afetar o
        // caminho de execução real (que preserva a ordem original dos checks).
        if (toggleService?.isExecutionEnabled == false) {
            // Se dexPrice já veio de RPC (WebSocket stale), reutiliza diretamente —
            // uma segunda chamada getSlot0 retornaria o mesmo sqrtPriceX96 on-chain
            // e dobraria a latência sem benefício. Só refetch quando o preço inicial
            // veio do cache WebSocket (pode ter envelhecido durante a avaliação).
            val freshDexPriceShadow = if (dexPriceFromRpc) dexPrice
            else execution.withRetry("fetchDexPrice.shadow[${pair.id}]") {
                fetchDexPriceForPair(effectivePair)
            }
            if (freshDexPriceShadow == null) {
                log.warn("[{}] Shadow: DEX price indisponível.", pair.id)
                return
            }
            val freshSpreadShadow = when (direction) {
                TradeDirection.DEX_SELL ->
                    freshDexPriceShadow.subtract(cexAsk).divide(cexAsk, 8, RoundingMode.HALF_UP)
                TradeDirection.DEX_BUY  ->
                    cexBid.subtract(freshDexPriceShadow).divide(freshDexPriceShadow, 8, RoundingMode.HALF_UP)
            }
            if (TradeDirection.from(cexMidPrice, freshDexPriceShadow) != direction || freshSpreadShadow <= dynamicFloor) {
                log.warn("[{}] Shadow: spread expirou {}% → {}% (min={}%)", pair.id,
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    freshSpreadShadow.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    dynamicFloor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP))
                return
            }
            log.info(objectMapper.writeValueAsString(TradeEvent(
                event    = "TRADE_DISPATCHING",
                stage    = "STRATEGY[SHADOW]",
                pair     = pair.id,
                side     = side,
                sizeBase = effectiveTradeSizeBase.setScale(6, RoundingMode.HALF_UP).toPlainString(),
                metrics  = expectedMetrics,
                context  = TradeContext(
                    wallet            = "Bot",
                    ethBalanceBefore  = if (pair.baseIsNativeEth) baseBalance.toPlainString() else ethBalance.toPlainString(),
                    usdcBalanceBefore = if (direction == TradeDirection.DEX_BUY) usdcBalance.toPlainString()
                                        else pairInventory.currentUsdcBalance().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    usdcAllowance     = "N/A",
                    dexPrice          = freshDexPriceShadow.toPlainString(),
                    poolFee           = effectivePair.poolFee,
                    poolTickSpacing   = effectivePair.poolTickSpacing,
                ),
            )))
            hedged.recordShadowEntry(
                pair              = effectivePair,
                direction         = direction,
                amount            = effectiveTradeSizeBase,
                dexPrice          = freshDexPriceShadow,
                expectedFillPrice = expectedFillPrice,
                expectedMetrics   = expectedMetrics,
                tradeType         = winnerTradeType,
                exchangeId        = effectiveCexClient.exchangeId()
            )
            metrics.recordShadowOpportunity(pair.id)
            lastTradeTime = System.currentTimeMillis()
            
            // Notificação do simulador (Shadow Mode)
            alertNotifier.sendTradeNotification(
                side     = "HEDGE_OPEN_SHADOW[${pair.id}/${side}]",
                amount   = effectiveTradeSizeBase,
                deltaUsd = expectedMetrics.netProfitUsd.toBigDecimal(),
                totalUsd = BigDecimal.ZERO,
                txHash   = "SHADOW_MODE",
            )
            
            return
        }

        // ── Verificações operacionais de saldo (apenas execução real) ─────────────
        if (!checkCexBalance(direction, effectiveTradeSizeBase, cexAsk, winnerTradeType, winner.leverage)) {
            log.warn("[{}] CEX sem saldo suficiente — trade pulado.", pair.id)
            return
        }

        if (!checkDexBalance(
                targetPair     = pair,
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
            val cexSnapPre = cexInventory.snapshot()
            val portfolioValueBefore = pairInventory.cachedBaseBalance
                .multiply(cexMidPrice)
                .add(pairInventory.currentUsdcBalance())
                .add(cexSnapPre?.usdBalance ?: BigDecimal.ZERO)
                .setScale(4, RoundingMode.HALF_UP)

            // ── Fresh DEX price guard (garante spread ainda válido imediatamente antes da execução) ──
            val freshDexPrice = execution.withRetry("fetchDexPrice.guard[${pair.id}]") {
                fetchDexPriceForPair(effectivePair)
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
            if (TradeDirection.from(cexMidPrice, freshDexPrice) != direction || freshSpread <= dynamicFloor) {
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

            metrics.recordTrade(latencyMs)
            lastTradeTime = System.currentTimeMillis()

            val hedgeResult = try {
                hedged.executePairHedgedTrade(
                    pair               = effectivePair,
                    direction          = direction,
                    amount             = effectiveTradeSizeBase,
                    dexPrice           = freshDexPrice,
                    cexAsk             = cexAsk,
                    cexBid             = cexBid,
                    expectedFillPrice  = expectedFillPrice,
                    expectedMetrics    = expectedMetrics,
                    cexOverride        = effectiveCexClient,
                    tradeType          = winnerTradeType,
                    preloadedSqrtPrice = dexFeed.latestSqrtPriceFor(effectivePair),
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

                    val equityDelta = totalUsd.subtract(portfolioValueBefore)
                    recordAndCheckPnlDivergence(hedgeResult.netProfitUsd, equityDelta)

                    val gainPct = if (totalUsd > BigDecimal.ZERO)
                        equityDelta.divide(totalUsd, 6, RoundingMode.HALF_UP).multiply(HUNDRED)
                    else BigDecimal.ZERO
                    alertNotifier.sendTradeNotification(
                        side     = "HEDGE_OPEN[${pair.id}/${side}]",
                        amount   = effectiveTradeSizeBase,
                        // Lucro travado pelo spread na entrada — NÃO equityDelta (MTM ruidoso).
                        deltaUsd = hedgeResult.netProfitUsd ?: BigDecimal.ZERO,
                        totalUsd = totalUsd,
                        txHash   = hedgeResult.dexTxHash ?: "N/A",
                    )
                }
                hedgeResult.splitFill -> {
                    log.warn("[{}] Split fill — posição marcada ORPHAN. Intervenção manual necessária.",
                        pair.id)
                    alertNotifier.sendTradeNotification(
                        side     = "SPLIT_FILL[${pair.id}]",
                        amount   = effectiveTradeSizeBase,
                        deltaUsd = BigDecimal.ZERO,
                        totalUsd = BigDecimal.ZERO,
                        txHash   = hedgeResult.dexTxHash ?: "N/A",
                    )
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

    // ─── Implementação padrão de validação de saldo CEX ───────────────────────

    /**
     * Valida o saldo CEX para o trade.
     *
     * Sobrescrito por [PerpArbEngine] para usar [com.uniswap.lab.cex.PerpMarginService]
     * (apenas USDT de margem, sem token base físico).
     *
     * Implementação padrão (SPOT): delega para [CexInventoryService.hasAdequateBalance].
     *
     * @param leverage Alavancagem cross margin do par no exchange selecionado pelo SOR.
     *                 Aplicada no branch PERP para calcular margem real (nocional / leverage).
     */
    protected open fun checkCexBalance(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexAsk: BigDecimal,
        tradeType: CexTradeType = CexTradeType.SPOT,
        leverage: Int = 1,
    ): Boolean {
        val now = System.currentTimeMillis()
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
            leverage           = leverage,
        )
    }

    // ─── Helpers privados ─────────────────────────────────────────────────────

    private fun computeExpectedFillPrice(
        bookDepth:     OrderBookDepth,
        direction:     TradeDirection,
        tradeSizeBase: BigDecimal,
    ): BigDecimal? {
        val levels = when (direction) {
            TradeDirection.DEX_SELL -> bookDepth.asks
            TradeDirection.DEX_BUY  -> bookDepth.bids
        }

        var remaining  = tradeSizeBase
        var totalCost  = BigDecimal.ZERO

        for (level in levels) {
            if (remaining <= BigDecimal.ZERO) break
            val filled = remaining.min(level.quantity)
            totalCost  = totalCost.add(filled.multiply(level.price))
            remaining  = remaining.subtract(filled)
        }

        if (remaining > BigDecimal.ZERO) return null

        return totalCost.divide(tradeSizeBase, 8, RoundingMode.HALF_UP)
    }

    /**
     * Retorna o preço DEX via RPC, reutilizando o cache se ainda válido.
     *
     * Pools com WebSocket stale (ex: cbBTC/USDC fee=100 com swaps esparsos) causariam
     * um eth_call getSlot0 a cada tick. O cache de [RPC_DEX_PRICE_TTL_MS] elimina
     * chamadas redundantes: ticks intermediários reutilizam o último valor sem I/O.
     */
    private fun fetchRpcDexPriceCached(): BigDecimal? {
        val now = System.currentTimeMillis()
        val cached = cachedRpcDexPrice
        if (cached != null && (now - rpcDexPriceFetchedAtMs) < RPC_DEX_PRICE_TTL_MS) return cached
        val fresh = execution.withRetry("fetchDexPrice[${pair.id}]") { fetchDexPriceForPair(pair) }
            ?: return null
        cachedRpcDexPrice      = fresh
        rpcDexPriceFetchedAtMs = now
        return fresh
    }

    private fun refreshLiquidityIfStale() {
        val now = System.currentTimeMillis()
        if (now - liquidityFetchedAtMs < LIQUIDITY_TTL_MS) return
        try {
            cachedLiquidity      = fetchPoolLiquidityForPair(pair)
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

            val rawImpact = amountInRaw.divide(vReserve, 8, RoundingMode.HALF_UP)

            // Pools com tick_spacing estreito (ex: fee=100/tick=1) distribuem liquidez em
            // muitos ticks finos. A fórmula de reserva virtual usa apenas o tick ativo,
            // subestimando a profundidade real do pool e produzindo impactos artificialmente
            // próximos de 100%. Se o valor calculado excede 10× o floor configurado,
            // assumimos que é um artefato de tick estreito e usamos o fallback.
            val singleTickArtifactCap = priceImpactFloor.multiply(BigDecimal("10"))
            if (rawImpact > singleTickArtifactCap) return priceImpactFloor

            rawImpact.max(priceImpactFloor).min(BigDecimal.ONE)
        } catch (e: Exception) {
            log.debug("[{}] computePriceImpact falhou: {}", pair.id, e.message)
            priceImpactFloor
        }
    }

    private fun recordAndCheckPnlDivergence(reportedPnl: BigDecimal?, equityDelta: BigDecimal) {
        val pnl = reportedPnl ?: BigDecimal.ZERO
        sessionReportedPnl       = sessionReportedPnl.add(pnl)
        sessionRealPnlCheckCount++

        val divergence    = pnl.subtract(equityDelta).abs()
        val divergencePct = if (pnl.abs() > BigDecimal.ZERO)
            divergence.divide(pnl.abs(), 4, RoundingMode.HALF_UP).multiply(BigDecimal("100"))
        else BigDecimal.ZERO

        if (divergencePct > BigDecimal("50")) {
            log.warn(
                "[{}] PNL_DIVERGENCE — reportado=\${} real=\${} divergência={}%",
                pair.id,
                pnl.setScale(4, RoundingMode.HALF_UP),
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
