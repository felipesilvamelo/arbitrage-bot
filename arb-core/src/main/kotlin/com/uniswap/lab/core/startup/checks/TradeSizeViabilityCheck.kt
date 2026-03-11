package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

@Component
class TradeSizeViabilityCheck(
    private val pairProps:      PairArbitrageProperties,
    private val execution:      ExecutionService,
    private val priceFeed:      PriceFeed,
    private val cexFeeProvider: CexFeeProvider,
    private val profileConfig:  ArbitrageProfileConfig,
) : PreflightCheck {
    override val name     = "PAIR_VIABILITY"
    override val severity = CheckSeverity.WARNING

    override fun run(): CheckResult = runCatching {
        val takerFee  = cexFeeProvider.getTakerFeeRate()
        val settings  = profileConfig.current()
        val lines     = mutableListOf<String>()
        var anyViable = false

        for (pair in pairProps.activePairs()) {
            val dexPrice = execution.fetchDexPrice(pair)
            val cexPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)

            if (dexPrice == null || cexPrice == null || dexPrice <= BigDecimal.ZERO || cexPrice <= BigDecimal.ZERO) {
                lines += "  ${pair.id.padEnd(12)} sem preço disponível  (DEX=$dexPrice  CEX=$cexPrice)"
                continue
            }

            val tradeSize  = pair.tradeSizeUsd ?: BigDecimal("100")
            // Mesmo cálculo de gasCostUsd do ArbEngine: 200k gas × 0.1 gwei × dexPrice / 1e18
            val gasCostUsd = BigDecimal(BigInteger.valueOf(200_000L).multiply(BigInteger.valueOf(100_000_000L)))
                .divide(BigDecimal("1e18"), 18, RoundingMode.HALF_UP)
                .multiply(dexPrice)
                .setScale(4, RoundingMode.HALF_UP)
            val poolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
            val poolFeeUsd = poolFeePct.multiply(tradeSize).setScale(4, RoundingMode.HALF_UP)
            val cexFeeUsd  = takerFee.multiply(tradeSize).setScale(4, RoundingMode.HALF_UP)
            val minProfit  = pair.minNetProfitUsd ?: settings.minNetProfitUsd
            val floor      = gasCostUsd.add(poolFeeUsd).add(cexFeeUsd).add(minProfit)
                .divide(tradeSize, 6, RoundingMode.CEILING)

            val spread = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 8, RoundingMode.HALF_UP)
            val viable = spread > floor
            if (viable) anyViable = true

            val spreadPct = spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val floorPct  = floor.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)
            val mark      = if (viable) "✅ viável" else "❌ abaixo do floor"
            lines += "  ${pair.id.padEnd(12)} DEX=\$${dexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "CEX=\$${cexPrice.setScale(4, RoundingMode.HALF_UP)}  " +
                     "spread=${spreadPct}%  floor=${floorPct}%  $mark"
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
