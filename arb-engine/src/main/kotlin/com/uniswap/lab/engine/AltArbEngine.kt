package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Engine de arbitragem hedge delta-neutro para pares ERC-20 exóticos (LINK/USDC, UNI/USDC, etc.).
 *
 * Especialização de [ArbEngine] para pares onde o token base é um ERC-20 (baseIsNativeEth = false).
 * Diferenças em relação ao [ArbEngine] nativo:
 *
 *  - **Saldo DEX_SELL**: posição sintética — o bot não precisa ter o token na carteira DEX;
 *    o saldo disponível da CEX (USDC) determina o sizing.
 *  - **Sizing CEX**: derivado do saldo USDC disponível na CEX (`cexInventory.snapshot().usdBalance`)
 *    em vez do saldo de wallet ETH.
 *  - **Preço ETH para gas**: buscado separadamente via `priceFeed.getLatestPriceFor("ETH-USDT")`
 *    porque o mid-price da CEX é o preço do token base (ex.: LINK), não o preço do ETH.
 *
 * Instanciado por [com.uniswap.lab.app.config.PairEngineConfig] para todos os pares
 * com `baseIsNativeEth = false`.
 */
class AltArbEngine(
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
) : ArbEngine(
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
) {

    /**
     * ERC-20: posição sintética — o bot opera sem precisar do token base na carteira DEX.
     * O sizing é determinado pelo saldo USDC disponível na CEX (ver [computeSellTradeSize]).
     * Nunca retorna null: ERC-20 DEX_SELL nunca é bloqueado por saldo de wallet.
     */
    override fun resolveBaseForSell(cexExecutionPrice: BigDecimal): BigDecimal? = BigDecimal.ZERO

    /**
     * ERC-20: dimensionamento derivado do saldo USDC da CEX, não do saldo de wallet.
     *
     * Se [fixedTradeUsd] estiver configurado: divide pelo preço de execução da CEX.
     * Caso contrário: usa `tradeSizeFactor` × saldo USDC disponível na CEX snapshot.
     *
     * [baseBalance] é ignorado (sempre BigDecimal.ZERO para ERC-20 DEX_SELL).
     */
    override fun computeSellTradeSize(
        baseBalance:       BigDecimal,
        fixedTradeUsd:     BigDecimal?,
        cexExecutionPrice: BigDecimal,
        defaults:          ArbitrageDefaults,
    ): BigDecimal = if (fixedTradeUsd != null)
        fixedTradeUsd.divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
    else {
        val cexSnap      = cexInventory.snapshot()
        val availableUsdc = cexSnap?.usdBalance ?: BigDecimal.ZERO
        availableUsdc.multiply(defaults.tradeSizeFactor)
            .divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
    }

    /**
     * ERC-20: o mid-price da CEX é o preço do token base (ex.: LINK/USDT), não ETH/USDT.
     * Para calcular o custo de gas em USD (gas é pago em ETH na Base L2), buscamos
     * o preço ETH separadamente via feed de preços.
     *
     * Retorna null (sinalizando skip) se o preço ETH estiver indisponível.
     */
    override fun resolveEthPriceForGas(cexMidPrice: BigDecimal): BigDecimal? =
        priceFeed.getLatestPriceFor("ETH-USDT")
            ?: run { logSkipIfDue("NO_ETH_PRICE", "preço ETH indisponível para cálculo de gas"); null }
}
