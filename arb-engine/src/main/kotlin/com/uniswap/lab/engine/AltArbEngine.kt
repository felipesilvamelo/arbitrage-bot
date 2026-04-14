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
import org.slf4j.LoggerFactory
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
    tradingStateManager:     TradingStateManager? = null,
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
    tradingStateManager        = tradingStateManager,
) {
    private val log = LoggerFactory.getLogger(AltArbEngine::class.java)

    /**
     * ERC-20: retorna o saldo real do token base na carteira DEX.
     *
     * Diferente do [BaseArbEngine] (que retorna null quando saldo é zero, bloqueando o evaluate),
     * aqui retornamos o valor real (pode ser zero) e deixamos o [computeSellTradeSize] limitar
     * o sizing. Retorna null apenas em caso de falha de I/O (sinaliza skip da avaliação).
     *
     * O swap on-chain na Uniswap exige que o token base esteja na carteira — sem o token,
     * a transação reverte e desperdiça gas.
     */
    override fun resolveBaseForSell(cexExecutionPrice: BigDecimal): BigDecimal? {
        return try { pairInventory.getBaseBalance() }
        catch (e: Exception) {
            log.warn("[{}] Falha ao ler saldo {}: {}", pair.id, pair.baseToken.symbol, e.message)
            null
        }
    }

    /**
     * ERC-20: dimensionamento derivado do saldo USDC da CEX, limitado pelo saldo real
     * do token base na carteira DEX.
     *
     * Se [fixedTradeUsd] estiver configurado: divide pelo preço de execução da CEX.
     * Caso contrário: usa `tradeSizeFactor` × saldo USDC disponível na CEX snapshot.
     *
     * O resultado é limitado por [baseBalance] (saldo real do token na wallet) para
     * evitar enviar transações on-chain que revertariam por falta do token.
     */
    override fun computeSellTradeSize(
        baseBalance:       BigDecimal,
        fixedTradeUsd:     BigDecimal?,
        cexExecutionPrice: BigDecimal,
        defaults:          ArbitrageDefaults,
    ): BigDecimal {
        val cexDerivedSize = if (fixedTradeUsd != null)
            fixedTradeUsd.divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
        else {
            val cexSnap       = cexInventory.snapshot()
            val availableUsdc = cexSnap?.usdBalance ?: BigDecimal.ZERO
            availableUsdc.multiply(defaults.tradeSizeFactor)
                .divide(cexExecutionPrice, pair.baseToken.decimals, RoundingMode.DOWN)
        }
        // Limitar ao saldo real do token base na carteira DEX
        return cexDerivedSize.min(baseBalance)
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
