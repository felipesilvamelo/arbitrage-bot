package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.PerpMarginService
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.risk.PerpMarginHealthCheck
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.core.service.TradingStateManager
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Motor de arbitragem hedge delta-neutro para contratos perpétuos (PERP).
 *
 * Especialização PERP de [BaseArbEngine] com toda a lógica de derivativos isolada
 * sem branches condicionais mistos (`if (tradeType == CexTradeType.PERP)`).
 *
 * Responsabilidades exclusivas deste motor:
 *  - **Custo de Funding**: calcula o custo de funding rate e rejeita trades com taxa adversa
 *    acima do limite [PairConfig.CexExchangeConfig.maxFundingRatePct].
 *  - **Limite de Posições**: bloqueia novos trades quando o número de posições PERP abertas
 *    atinge [maxConcurrentPerpPositions] (leitura O(1) via contador atômico).
 *  - **Buffer de Margem configurável**: protege contra liquidação exigindo USDT disponível ≥
 *    [perpMarginBufferMultiplier]× o nocional. Default 1.5× (mínimo recomendado 1.2×, antes era 2× hardcoded).
 *  - **Validação de Margem**: usa [PerpMarginService] para validar apenas USDT de margem,
 *    sem verificar saldo físico do token base (invariante de eficiência de capital PERP).
 *
 * Direções de execução PERP:
 *  - DEX_SELL → compra ETH na DEX, abre Long PERP na CEX (paga funding se fundingRate > 0)
 *  - DEX_BUY  → vende ETH na DEX, abre Short PERP na CEX (paga funding se fundingRate < 0)
 *
 * O encerramento de posições PERP é exclusivo do [com.uniswap.lab.core.exit.ExitEngineService]
 * via [HedgedExecutionService.closeHedgePosition] com `reduceOnly=true`.
 *
 * NÃO é um @Service Spring — instanciado pelo [com.uniswap.lab.app.config.PairEngineConfig].
 */
class PerpArbEngine(
    pair:                    PairConfig,
    execution:               ExecutionService,
    poolReader:              PoolStateReader,
    dexRegistry:             DexAdapterRegistry,
    hedged:                  HedgedExecutionService,
    pairInventory:           PairInventoryService,
    cexInventory:            CexInventoryService,
    priceFeed:               OkxPriceFeed,
    dexFeed:                 UniswapDexPriceFeed,
    metrics:                 ArbitrageMetrics,
    telegram:                TelegramNotifier,
    objectMapper:            ObjectMapper,
    maxReverts:              Int        = 5,
    cooldownMin:             Long       = 5L,
    cexFeeProvider:          CexFeeProvider,
    cooldownBetweenTradesMs: Long       = 3_000L,
    gasPriceGwei:            Double     = 0.1,
    loggingConfig:           ArbitrageLoggingConfig = ArbitrageLoggingConfig(),
    cexRegistry:             CexClientRegistry,
    fundingRateService:      CexFundingRateService,
    dailyLossLimitUsd:       BigDecimal?            = null,
    maxConcurrentPerpPositions: Int                 = 5,
    gasPriceOracle:          com.uniswap.lab.core.blockchain.GasPriceOracle,
    sessionPnlAggregator:    SessionPnlAggregator?  = null,
    toggleService:           TradingModeToggleService? = null,
    tradingStateManager:     TradingStateManager? = null,
    /** Serviço de validação de margem PERP — substitui a lógica SPOT de inventário físico. */
    private val perpMarginService: PerpMarginService,
    /**
     * Multiplicador do buffer de margem sobre o nocional do trade.
     * Default 1.5× — absorve gap de preço e funding fees acumuladas com margem confortável.
     * Valor mínimo recomendado: 1.2×. Injetado via [ExitEngineProperties.perpMarginBufferMultiplier].
     */
    private val perpMarginBufferMultiplier: BigDecimal = BigDecimal("1.5"),
    /**
     * Trava de saúde de margem CEX (Onda 2 — leverage 2x).
     * Bloqueia novas entradas quando a margem livre cai abaixo do threshold;
     * exits NUNCA são bloqueados (invariante inv.20).
     * Opcional para retrocompatibilidade com testes que não exercitam o caminho de risco.
     */
    private val perpMarginHealthCheck: PerpMarginHealthCheck? = null,
) : BaseArbEngine(
    pair                       = pair,
    execution                  = execution,
    poolReader                 = poolReader,
    dexRegistry                = dexRegistry,
    hedged                     = hedged,
    pairInventory              = pairInventory,
    cexInventory               = cexInventory,
    priceFeed                  = priceFeed,
    dexFeed                    = dexFeed,
    metrics                    = metrics,
    telegram                   = telegram,
    objectMapper               = objectMapper,
    maxReverts                 = maxReverts,
    cooldownMin                = cooldownMin,
    cexFeeProvider             = cexFeeProvider,
    cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
    gasPriceGwei               = gasPriceGwei,
    loggingConfig              = loggingConfig,
    cexRegistry                = cexRegistry,
    fundingRateService         = fundingRateService,
    dailyLossLimitUsd          = dailyLossLimitUsd,
    maxConcurrentPerpPositions = maxConcurrentPerpPositions,
    gasPriceOracle             = gasPriceOracle,
    sessionPnlAggregator       = sessionPnlAggregator,
    toggleService              = toggleService,
    tradingStateManager        = tradingStateManager,
) {
    private val log = LoggerFactory.getLogger(PerpArbEngine::class.java)

    // ─────────────────────────────────────────────────────────────────────────
    // Template Method overrides — lógica PERP isolada sem branches condicionais
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * PERP: posição sintética — token base não precisa estar na carteira DEX.
     *
     * Contratos perpétuos operam com margem USDT na CEX; o saldo físico do token
     * (ex.: LINK, UNI) é irrelevante para a execução. Nunca retorna null:
     * DEX_SELL em modo PERP nunca é bloqueado por ausência do token na wallet.
     */
    override fun resolveBaseForSell(cexExecutionPrice: BigDecimal): BigDecimal? = BigDecimal.ZERO

    /**
     * PERP: dimensionamento derivado do [PairConfig.tradeSizeUsd] configurado,
     * não do saldo de token físico na carteira.
     *
     * [baseBalance] é ignorado (sempre [BigDecimal.ZERO] em modo PERP).
     */
    override fun computeSellTradeSize(
        baseBalance:       BigDecimal,
        fixedTradeUsd:     BigDecimal?,
        cexExecutionPrice: BigDecimal,
        defaults:          ArbitrageDefaults,
    ): BigDecimal = if (fixedTradeUsd != null)
        fixedTradeUsd.divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
    else {
        val snap = cexInventory.snapshot()
        val availableUsdt = snap?.usdBalance ?: BigDecimal.ZERO
        availableUsdt.multiply(defaults.tradeSizeFactor)
            .divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
    }

    /**
     * Calcula o custo de funding rate e valida se está dentro do limite configurado.
     *
     * Invariante de direção de funding:
     *  - DEX_SELL → Long PERP na CEX → paga funding quando `fundingRate > 0`
     *  - DEX_BUY  → Short PERP na CEX → paga funding quando `fundingRate < 0`
     *
     * Se o funding rate adverso exceder [PairConfig.CexExchangeConfig.maxFundingRatePct],
     * retorna [MarginCostResult.skipReason] não-null para abortar o trade.
     */
    override fun resolveMarginCosts(
        exchangeId: String,
        productId: String,
        direction: TradeDirection,
        tradeSizeUsd: BigDecimal,
        defaults: ArbitrageDefaults,
    ): MarginCostResult {
        val fundingRate = fundingRateService.getLatestFundingRate(exchangeId, productId)
            ?: run {
                // Fail-closed per-product: se o produto está registado como PERP mas o
                // cache ainda não possui o rate DESTE produto específico, bloqueia o trade.
                // Evita abrir posições cegas ao funding rate nos primeiros segundos pós-boot
                // ou quando o refresh falhou para este produto em particular.
                if (fundingRateService.isRegisteredPerp(exchangeId, productId) &&
                    !fundingRateService.hasRateForProduct(exchangeId, productId)) {
                    return MarginCostResult(
                        costUsd = BigDecimal.ZERO,
                        skipReason = "funding cache frio — aguardando primeiro refresh de $exchangeId:$productId",
                    )
                }
                // Produto não-PERP: fail-open conservador.
                return MarginCostResult(costUsd = BigDecimal.ZERO, skipReason = null)
            }

        val isFundingAdverse = when (direction) {
            TradeDirection.DEX_SELL -> fundingRate > BigDecimal.ZERO
            TradeDirection.DEX_BUY  -> fundingRate < BigDecimal.ZERO
        }

        if (!isFundingAdverse) return MarginCostResult(costUsd = BigDecimal.ZERO, skipReason = null)

        if (defaults.strictFundingEntry && isFundingAdverse) {
            return MarginCostResult(
                costUsd = BigDecimal.ZERO,
                skipReason = "funding rate adverso ($fundingRate) não permitido em strict-funding-entry modo"
            )
        }

        val fundingCostUsd = fundingRate.abs()
            .multiply(tradeSizeUsd)
            .setScale(4, RoundingMode.HALF_UP)

        // Valida se o funding rate adverso está dentro do limite configurado
        val winnerCexConfig = pair.cexCandidates.firstOrNull {
            it.exchangeId.uppercase() == exchangeId.uppercase() && it.productId == productId
        }
        val maxFundingRate = winnerCexConfig?.maxFundingRatePct ?: BigDecimal("0.001")

        val skipReason = if (fundingRate.abs() > maxFundingRate) {
            "funding rate adverso $fundingRate supera limite $maxFundingRate " +
            "para ${pair.id} ${direction.label} — PERP rejeitado"
        } else null

        return MarginCostResult(costUsd = fundingCostUsd, skipReason = skipReason)
    }

    /**
     * Verifica se o limite de posições PERP simultâneas foi atingido.
     *
     * Soma posições reais e shadow — o limite é estrutural (risco), não de capital.
     * Leitura O(1) via [HedgedExecutionService.openPerpCount] e
     * [HedgedExecutionService.openShadowPerpCount] — sem I/O no hot-path.
     */
    override fun evaluatePositionLimits(): String? {
        val realCount   = hedged.openPerpCount()
        val shadowCount = hedged.openShadowPerpCount()
        val totalCount  = realCount + shadowCount
        return if (totalCount >= maxConcurrentPerpPositions)
            "limite de $maxConcurrentPerpPositions posições PERP atingido " +
            "(reais: $realCount, shadow: $shadowCount) — aguardando ExitEngine fechar posições existentes"
        else null
    }

    /**
     * Verifica o buffer de margem configurável para proteção contra liquidação.
     *
     * Com leverage cross, a margem real exigida pelo exchange é `nocional / leverage`.
     * Aplicamos [perpMarginBufferMultiplier] sobre essa base para garantir folga
     * antes de abrir nova posição PERP.
     *
     * Fórmula: `marginRequired = (tradeSizeUsd × perpMarginBufferMultiplier) / leverage`.
     *
     * Exemplo (default `perpMarginBufferMultiplier=1.2`):
     *  - 1x: trade $1.000 → buffer $1.200
     *  - 2x: trade $1.000 → buffer  $600 (libera 50% de capital CEX)
     */
    override fun calculateRequiredLeverageBalance(tradeSizeUsd: BigDecimal, leverage: Int): String? {
        val safeLeverage = leverage.coerceAtLeast(1).toBigDecimal()
        val marginRequired = tradeSizeUsd
            .multiply(perpMarginBufferMultiplier)
            .divide(safeLeverage, 2, RoundingMode.HALF_UP)
        val snap = cexInventory.snapshot() ?: return null
        return if (snap.usdBalance < marginRequired)
            "PERP margin buffer insuficiente: USDT=${snap.usdBalance.setScale(2, RoundingMode.HALF_UP)} " +
            "< ${perpMarginBufferMultiplier.stripTrailingZeros().toPlainString()}× margin=${marginRequired.setScale(2, RoundingMode.HALF_UP)} (leverage=${leverage}x)"
        else null
    }

    /**
     * Valida margem USDT para o trade PERP via [PerpMarginService].
     *
     * Invariante de Eficiência de Capital PERP:
     * NÃO verifica saldo físico do token base — contratos perpétuos operam com margem USDT.
     * Aplica-se tanto a DEX_BUY (Short PERP) quanto a DEX_SELL (Long PERP).
     * O leverage do par divide o nocional para obter a margem real exigida.
     */
    override fun checkCexBalance(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexAsk: BigDecimal,
        tradeType: CexTradeType,
        leverage: Int,
    ): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastCexQuoteRefreshMs > 30_000L) {
            cexInventory.refreshBalances()
            lastCexQuoteRefreshMs = now
        }
        return perpMarginService.hasAdequatePerpMargin(
            direction          = direction,
            tradeSizeBase      = tradeSizeBase,
            cexAsk             = cexAsk,
            bufferMultiplier   = pair.cexBalanceBufferPct ?: DEFAULT_CEX_BALANCE_BUFFER,
            minCexQuoteReserve = pair.minCexQuoteReserve,
            leverage           = leverage,
        )
    }

    /**
     * Trava de risco baseada na saúde holística da conta CEX (Onda 2 — leverage 2x).
     *
     * Sob 2x cross margin, a tolerância a movimentos adversos cai pela metade. Para evitar
     * empilhar nova exposição quando a conta já está sob estresse, consultamos o
     * [PerpMarginHealthCheck] que monitora `marginRatio` em background via
     * [com.uniswap.lab.cex.CexAccountHealthService]. Quando a margem livre cai abaixo
     * de [com.uniswap.lab.core.risk.PerpMarginHealthCheck.minFreeMarginRatio] (default 30%),
     * bloqueamos entradas novas — sem afetar o [com.uniswap.lab.core.exit.ExitEngineService],
     * que continua fechando posições existentes (invariante inv.20).
     *
     * Fail-open quando [perpMarginHealthCheck] não foi injetado (ex: testes legados).
     */
    override fun evaluateRiskGuards(): String? {
        val check = perpMarginHealthCheck ?: return null
        return if (!check.canOpenNewPosition()) check.blockReason() else null
    }
}
