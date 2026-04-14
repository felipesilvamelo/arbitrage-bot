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
import com.uniswap.lab.core.service.TradingStateManager
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import java.math.BigDecimal

/**
 * Motor de arbitragem hedge delta-neutro para pares SPOT nativos (ETH/USDC e similares).
 *
 * Especialização SPOT de [BaseArbEngine]:
 * - Sem custo de funding (perpétuos) — os hooks de margem retornam valores nulos/zero.
 * - Sem limite de posições simultâneas — cada trade SPOT é independente.
 * - Sem requisito de buffer de alavancagem — o saldo físico do token base é verificado.
 *
 * Toda a lógica PERP (funding rate, margem, posições abertas) está isolada em [PerpArbEngine].
 *
 * Focado em pares onde o token base é ETH nativo (`baseIsNativeEth = true`).
 * Lógica ERC-20 foi extraída para [AltArbEngine].
 *
 * NÃO é um @Service Spring — instanciado programaticamente pelo
 * [com.uniswap.lab.app.config.PairEngineConfig] a partir do YAML.
 */
open class ArbEngine(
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
    // ArbEngine (SPOT) usa os defaults da BaseArbEngine:
    // - resolveMarginCosts()              → custo zero, sem skip (sem funding rate)
    // - evaluatePositionLimits()          → null (sem limite de posições SPOT)
    // - calculateRequiredLeverageBalance() → null (sem requisito de alavancagem)
    // - checkCexBalance()                 → delega para CexInventoryService.hasAdequateBalance()

    companion object {
        /** Re-exporta constante da BaseArbEngine para retrocompatibilidade com testes existentes. */
        val DEFAULT_PRICE_IMPACT_EST_PCT get() = BaseArbEngine.DEFAULT_PRICE_IMPACT_EST_PCT
        val DEFAULT_CEX_BALANCE_BUFFER   get() = BaseArbEngine.DEFAULT_CEX_BALANCE_BUFFER
    }
}
