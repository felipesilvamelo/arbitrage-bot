package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.RoundingMode

@Component
class TakerFeeCheck(
    private val cexFeeProvider: CexFeeProvider,
    private val cexRegistry: CexClientRegistry,
) : PreflightCheck {
    override val name = "TAKER_FEE"
    override val severity = CheckSeverity.WARNING

    override fun run(): CheckResult = runCatching {
        val lines = cexRegistry.enabledExchangeIds().map { exchangeId ->
            val fee = cexFeeProvider.getTakerFeeRate(exchangeId)
            val pct = fee.multiply(java.math.BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)
            "$exchangeId taker fee: ${pct}% (real)"
        }
        CheckResult(name, true, lines.joinToString(" | "), CheckSeverity.WARNING)
    }.getOrElse { ex ->
        CheckResult(name, false, "Falha ao verificar taker fee: ${ex.message}", CheckSeverity.WARNING)
    }
}
