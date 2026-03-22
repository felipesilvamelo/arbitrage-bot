package com.uniswap.lab.core.startup

import com.uniswap.lab.core.blockchain.NonceManager
import com.uniswap.lab.core.execution.HedgeReconciliationService
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component

/**
 * Orquestrador de preflight checks — executa todos os [PreflightCheck] registrados
 * antes de iniciar o loop de arbitragem.
 *
 * Checks com [CheckSeverity.CRITICAL] bloqueiam o boot se falharem.
 * Checks com [CheckSeverity.WARNING] apenas emitem log de aviso.
 */
@Component
@Order(1)
class StartupHealthCheck(
    private val checks:         List<PreflightCheck>,
    private val reconciliation: HedgeReconciliationService,
    private val nonceManager:   NonceManager,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(StartupHealthCheck::class.java)

    override fun run(args: ApplicationArguments) {
        log.info("[PREFLIGHT] ════════════════════════════════════════════")
        log.info("[PREFLIGHT]     Verificando conexões antes de iniciar   ")
        log.info("[PREFLIGHT] Executando {} preflight checks", checks.size)
        log.info("[PREFLIGHT] ════════════════════════════════════════════")

        val results = checks.map { check ->
            runCatching { check.run() }.getOrElse { e ->
                CheckResult(check.name, false, "Exceção: ${e.message}", check.severity)
            }
        }

        // Adiciona reconciliação de hedge órfão (não é PreflightCheck pois requer HedgeReconciliationService)
        val orphanResult = checkOrphanedHedge()

        log.info("[PREFLIGHT] ────────────────────────────────────────────")
        (results + orphanResult).forEach { r ->
            val tag = if (r.severity == CheckSeverity.WARNING) "WARN" else if (r.passed) " OK " else "FAIL"
            if (r.passed) log.info("[PREFLIGHT]  $tag  {}  {}", r.checkName.padEnd(22), r.message)
            else          log.error("[PREFLIGHT]  $tag  {}  {}", r.checkName.padEnd(22), r.message)
        }
        log.info("[PREFLIGHT] ────────────────────────────────────────────")

        val criticalFailed = results.filter { !it.passed && it.severity == CheckSeverity.CRITICAL }
        if (criticalFailed.isNotEmpty()) {
            throw IllegalStateException(
                "[PREFLIGHT] Bot não iniciou — ${criticalFailed.size} check(s) crítico(s) falharam: " +
                criticalFailed.joinToString(", ") { it.checkName }
            )
        }

        log.info("[PREFLIGHT]  Todas as verificações críticas passaram. Iniciando.")
        log.info("[PREFLIGHT] ════════════════════════════════════════════")

        // Inicializa NonceManager após preflight checks passarem (garante RPC disponível)
        try {
            nonceManager.initialize()
        } catch (e: Exception) {
            log.error("[PREFLIGHT] Falha ao inicializar NonceManager: {} — bot continuará com lazy init", e.message)
        }
    }

    private fun checkOrphanedHedge(): CheckResult = runCatching {
        val found = reconciliation.reconcileOrphanedEntry()
        if (found)
            CheckResult("ORPHAN_HEDGE", true, "posição órfã encontrada e processada")
        else
            CheckResult("ORPHAN_HEDGE", true, "nenhuma posição órfã")
    }.getOrElse { ex ->
        log.error("[PREFLIGHT] Falha na reconciliação de hedge órfão: {}", ex.message, ex)
        CheckResult("ORPHAN_HEDGE", false, "falha na reconciliação: ${ex.message}")
    }
}
