package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.RoundingMode

@Component
class TakerFeeCheck(private val cexFeeProvider: CexFeeProvider) : PreflightCheck {
    override val name = "TAKER_FEE"
    override val severity = CheckSeverity.WARNING

    override fun run(): CheckResult = runCatching {
        cexFeeProvider.refresh()
        val fee = cexFeeProvider.getTakerFeeRate()
        val pct = fee.multiply(java.math.BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)
        CheckResult(name, true, "OKX taker fee: ${pct}% (real)", CheckSeverity.WARNING)
    }.getOrElse { ex ->
        CheckResult(name, false, "Falha ao verificar taker fee: ${ex.message}", CheckSeverity.WARNING)
    }
}
