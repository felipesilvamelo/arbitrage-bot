package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class TradeSizeViabilityCheck(
    private val profileConfig: ArbitrageProfileConfig,
    private val cexFeeProvider: CexFeeProvider,
) : PreflightCheck {
    override val name = "TRADE_SIZE_VIABILITY"
    override val severity = CheckSeverity.WARNING

    override fun run(): CheckResult = runCatching {
        val settings    = profileConfig.current()
        val takerFee    = cexFeeProvider.getTakerFeeRate()
        val typicalSize = BigDecimal("100")
        val gasCost     = BigDecimal("0.05")
        val poolFee     = BigDecimal("0.0005").multiply(typicalSize)
        val cexFee      = takerFee.multiply(typicalSize)
        val totalCost   = gasCost.add(poolFee).add(cexFee)
        val minFloor    = totalCost.add(settings.minNetProfitUsd)
        val minSpreadPct = minFloor.divide(typicalSize, 6, RoundingMode.CEILING)
            .multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)
        CheckResult(
            name, true,
            "Spread mínimo para \$${settings.minNetProfitUsd} lucro: ${minSpreadPct}% " +
            "(custo total: \$${totalCost.setScale(4, RoundingMode.HALF_UP)})",
            CheckSeverity.WARNING,
        )
    }.getOrElse { ex ->
        CheckResult(name, false, "Falha ao calcular viabilidade: ${ex.message}", CheckSeverity.WARNING)
    }
}
