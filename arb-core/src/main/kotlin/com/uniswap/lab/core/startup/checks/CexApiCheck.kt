package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.RoundingMode

@Component
class CexApiCheck(
    private val cexRegistry: CexClientRegistry,
    private val cexInventory: CexInventoryService
) : PreflightCheck {
    override val name = "CEX_API"

    override fun run(): CheckResult = runCatching {
        // Pré-aquece o cache de inventory principal (costuma ser OKX via @Bean injetado)
        cexInventory.refreshBalances()

        val enabledIds = cexRegistry.enabledExchangeIds()
        if (enabledIds.isEmpty()) {
            return CheckResult(name, true, "Nenhuma CEX habilitada.")
        }
        
        val results = mutableListOf<String>()
        val failures = mutableListOf<String>()

        for (id in enabledIds) {
            val client = cexRegistry.getClient(id) ?: continue
            try {
                // Testa conectividade puxando USDT balance
                val usdBalance = client.getAccountBalance("USDT")
                results.add("$id: \$${usdBalance.setScale(2, RoundingMode.HALF_UP)}")
            } catch (e: Exception) {
                failures.add("$id falhou - ${e.message}")
            }
        }
        
        if (failures.isNotEmpty()) {
            return CheckResult(name, false, "Falha de comunicação CEX: ${failures.joinToString(" | ")}")
        }

        CheckResult(name, true, "Autenticado | Margem USDT [${results.joinToString(" | ")}]")
    }.getOrElse { ex ->
        CheckResult(name, false, ex.message ?: "erro desconhecido")
    }
}
