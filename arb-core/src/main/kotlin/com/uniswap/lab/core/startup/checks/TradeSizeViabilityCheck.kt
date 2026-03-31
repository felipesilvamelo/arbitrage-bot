package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class TradeSizeViabilityCheck(
    private val pairProps:      PairConfigProvider,
    private val poolReader:     PoolStateReader,
    private val priceFeed:      PriceFeed,
    private val cexFeeProvider: CexFeeProvider,
    private val defaults:       ArbitrageDefaults,
) : PreflightCheck {
    override val name     = "PAIR_VIABILITY"
    override val severity = CheckSeverity.WARNING

    override fun run(): CheckResult = runCatching {
        val lines     = mutableListOf<String>()
        var anyViable = false

        for (pair in pairProps.activePairs()) {
            val dexPrice = poolReader.fetchDexPrice(pair)
            val cexPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)

            if (dexPrice == null || cexPrice == null || dexPrice <= BigDecimal.ZERO || cexPrice <= BigDecimal.ZERO) {
                lines += "  ${pair.id.padEnd(12)} sem preço disponível  (DEX=$dexPrice  CEX=$cexPrice)"
                continue
            }

            val exchangeId = pair.cexCandidates.firstOrNull()?.exchangeId ?: "OKX"
            val takerFee   = cexFeeProvider.getTakerFeeRate(exchangeId)
            val tradeSize  = pair.tradeSizeUsd ?: BigDecimal("100")
            val gasCostUsd = BigDecimal(ExecutionService.GAS_ESTIMATE.multiply(ExecutionService.GAS_PRICE))
                .divide(BigDecimal("1e18"), 18, RoundingMode.HALF_UP)
                .multiply(dexPrice)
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

            val spreadPct      = spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val floorPct       = floor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val mark           = if (viable) "✅ viável" else "❌ abaixo do floor"
            val margemMinima   = tradeSize.add(pair.minCexQuoteReserve).setScale(2, RoundingMode.HALF_UP)
            val tradeSizeLabel = if (pair.tradeSizeUsd != null)
                "\$${tradeSize.setScale(2, RoundingMode.HALF_UP)}"
            else
                "\$${tradeSize.setScale(2, RoundingMode.HALF_UP)} (estimado)"
            lines += "  ${pair.id.padEnd(12)} DEX=\$${dexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "CEX=\$${cexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "spread=${spreadPct}%  floor=${floorPct}%  $mark  " +
                     "│  Margem CEX mín: \$${margemMinima} (trade=${tradeSizeLabel} + buffer=\$${pair.minCexQuoteReserve.setScale(2, RoundingMode.HALF_UP)})"
        }

        val summary = if (anyViable) "ao menos 1 par com spread viável" else "nenhum par com spread acima do floor"
        CheckResult(name, true, "$summary\n${lines.joinToString("\n")}", CheckSeverity.WARNING)
    }.getOrElse { ex ->
        CheckResult(name, false, "Falha ao calcular viabilidade: ${ex.message}", CheckSeverity.WARNING)
    }

    companion object {
        private val HUNDRED = BigDecimal("100")
    }
}
