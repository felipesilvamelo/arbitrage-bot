package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.RoundingMode

@Component
class CexApiCheck(private val cexInventory: CexInventoryService) : PreflightCheck {
    override val name = "CEX_API"

    override fun run(): CheckResult = runCatching {
        val snap = cexInventory.refreshBalances()
            ?: return CheckResult(name, false,
                "falha ao obter saldos — verifique OKX_API_KEY, OKX_SECRET_KEY, OKX_PASSPHRASE")
        // Perp-only: apenas USDT de margem é relevante
        CheckResult(name, true,
            "OKX autenticado | Margem USDT: \$${snap.usdBalance.setScale(2, RoundingMode.HALF_UP)}")
    }.getOrElse { ex ->
        CheckResult(name, false, ex.message ?: "erro desconhecido")
    }
}
