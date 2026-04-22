package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Verifica viabilidade de cada par ativo no startup.
 *
 * Para cada par, calcula se o spread atual cobre o floor de custo e reporta:
 *  - Spread vs floor de lucratividade
 *  - Margem mínima necessária na CEX — adaptativa por tipo de par:
 *    - **PERP**: `2 × tradeSizeUsd` (buffer de margem, alinhado com [PerpArbEngine])
 *    - **SPOT**: `tradeSizeUsd + minCexQuoteReserve` (saldo base + buffer)
 *
 * Gas calculado via [GasPriceOracle] (EIP-1559 dinâmico) com fallback para
 * [ExecutionService.GAS_PRICE] estático se o RPC estiver indisponível no startup.
 *
 * Cada par é logado em uma linha separada pelo [com.uniswap.lab.core.startup.StartupHealthCheck].
 * Severidade: WARNING — não bloqueia o boot.
 */
@Component
class TradeSizeViabilityCheck(
    private val pairProps:      PairConfigProvider,
    private val poolReader:     PoolStateReader,
    private val dexRegistry:    DexAdapterRegistry,
    private val priceFeed:      PriceFeed,
    private val cexFeeProvider: CexFeeProvider,
    private val defaults:       ArbitrageDefaults,
    private val gasPriceOracle: GasPriceOracle,
    private val exitProps:      ExitEngineProperties,
) : PreflightCheck {
    override val name     = "PAIR_VIABILITY"
    override val severity = CheckSeverity.WARNING

    companion object {
        private val HUNDRED    = BigDecimal("100")
        private val WEI_PER_ETH = BigDecimal("1e18")
    }

    override fun run(): CheckResult = runCatching {
        val lines     = mutableListOf<String>()
        var anyViable = false

        // Gas dinâmico via EIP-1559 oracle — fallback para preço estático se RPC falhar
        val gasPriceWei = runCatching {
            gasPriceOracle.fetchEip1559Params().effectiveGasPriceWei.toBigDecimal()
        }.getOrElse {
            ExecutionService.GAS_PRICE.toBigDecimal()
        }

        for (pair in pairProps.activePairs()) {
            val dexPrice = fetchDexPrice(pair)
            val cexPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)

            if (dexPrice == null || cexPrice == null || dexPrice <= BigDecimal.ZERO || cexPrice <= BigDecimal.ZERO) {
                lines += "  ${pair.id.padEnd(14)} sem preço disponível  (DEX=$dexPrice  CEX=$cexPrice)"
                continue
            }

            // Detecta tipo dominante do par (PERP tem prioridade se misto)
            val isPerp     = pair.cexCandidates.any { it.tradeType == CexTradeType.PERP }
            val typeLabel  = if (isPerp) "[PERP]" else "[SPOT]"
            val exchangeId = pair.cexCandidates.firstOrNull()?.exchangeId ?: "OKX"
            val takerFee   = cexFeeProvider.getTakerFeeRate(exchangeId)
            val tradeSize  = pair.tradeSizeUsd ?: BigDecimal("100")

            // Gas em USD: usa preço CEX do par se baseIsNativeEth, senão ETH-USDT
            val ethPriceUsd = if (pair.baseIsNativeEth) cexPrice
                else priceFeed.getLatestPriceFor("ETH-USDT") ?: cexPrice
            val gasCostUsd = BigDecimal(ExecutionService.GAS_ESTIMATE)
                .multiply(gasPriceWei)
                .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
                .multiply(ethPriceUsd)
                .setScale(4, RoundingMode.HALF_UP)

            val poolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
            val poolFeeUsd = poolFeePct.multiply(tradeSize).setScale(4, RoundingMode.HALF_UP)
            val cexFeeUsd  = takerFee.multiply(tradeSize).setScale(4, RoundingMode.HALF_UP)
            val minProfit  = pair.minNetProfitUsd ?: defaults.minNetProfitUsd
            val floor      = gasCostUsd.add(poolFeeUsd).add(cexFeeUsd).add(minProfit)
                .divide(tradeSize, 6, RoundingMode.CEILING)

            val spread = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 8, RoundingMode.HALF_UP)
            val viable = spread > floor
            if (viable) anyViable = true

            val spreadPct = spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val floorPct  = floor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val mark      = if (viable) "✅ viável" else "❌ abaixo do floor"

            // Margem mínima adaptativa por tipo de par
            val marginLabel = if (isPerp) {
                val marginMult = exitProps.perpMarginBufferMultiplier
                // Leverage máximo entre os candidatos PERP — divide a margem requerida.
                val leverage = pair.cexCandidates
                    .filter { it.tradeType == CexTradeType.PERP }
                    .maxOf { it.leverage }
                    .coerceAtLeast(1)
                val marginReq = tradeSize.multiply(marginMult)
                    .divide(leverage.toBigDecimal(), 2, RoundingMode.HALF_UP)
                "Margem USDT: \$$marginReq (${marginMult.stripTrailingZeros().toPlainString()}× trade ÷ ${leverage}x lev)"
            } else {
                val marginMin = tradeSize.add(pair.minCexQuoteReserve).setScale(2, RoundingMode.HALF_UP)
                "Margem CEX: \$$marginMin (trade + reserva \$${ pair.minCexQuoteReserve.setScale(2)})"
            }

            val tradeSizeLabel = "\$${tradeSize.setScale(2, RoundingMode.HALF_UP)}"
            lines += "  ${pair.id.padEnd(14)} $typeLabel  " +
                     "DEX=\$${dexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "CEX=\$${cexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "spread=${spreadPct}%  floor=${floorPct}%  $mark  │  $marginLabel  (trade=$tradeSizeLabel)"
        }

        val summary = if (anyViable) "ao menos 1 par com spread viável" else "nenhum par com spread acima do floor"
        CheckResult(name, true, "$summary\n${lines.joinToString("\n")}", CheckSeverity.WARNING)
    }.getOrElse { ex ->
        CheckResult(name, false, "Falha ao calcular viabilidade: ${ex.message}", CheckSeverity.WARNING)
    }

    /** Roteia busca de preço DEX pelo protocolo configurado no par. */
    private fun fetchDexPrice(pair: PairConfig): BigDecimal? =
        if (pair.dexProtocol == DexProtocol.UNISWAP_V4) poolReader.fetchDexPrice(pair)
        else dexRegistry.forPair(pair).fetchPrice(pair)
}
