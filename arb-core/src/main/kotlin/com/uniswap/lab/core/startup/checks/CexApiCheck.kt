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
        // Pré-aquece e valida conectividade do inventory principal (OKX via @Bean injetado).
        // Falha aqui indica credenciais inválidas ou API offline — bloqueia o startup.
        val snap = cexInventory.refreshBalances()
            ?: return CheckResult(name, false,
                "falha ao obter saldos — verifique OKX_API_KEY, OKX_SECRET_KEY, OKX_PASSPHRASE")

        val enabledIds = cexRegistry.enabledExchangeIds()
        if (enabledIds.isEmpty()) {
            return CheckResult(name, true, "OKX autenticado | Margem: \$${snap.usdBalance.setScale(2, RoundingMode.HALF_UP)} | Nenhuma CEX adicional habilitada.")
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
