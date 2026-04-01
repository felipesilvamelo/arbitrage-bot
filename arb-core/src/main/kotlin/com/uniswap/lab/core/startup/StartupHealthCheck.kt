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
 *
 * Saída estruturada em seções lógicas para facilitar leitura em logs de startup:
 *
 * ```
 * [PREFLIGHT] ══════════════════════════════════════════════════
 * [PREFLIGHT]   arb-engine | 8 checks executados
 * [PREFLIGHT] ══════════════════════════════════════════════════
 * [PREFLIGHT] ── Conectividade ──────────────────────────────────
 * [PREFLIGHT]   ✅  RPC_CONNECTIVITY    Base L2 ok | DEX = $1842.50
 * [PREFLIGHT]   ✅  PRICE_FEED          ETH-USDT=$1842 ✅ | LINK-USDT=$13.24 ✅
 * [PREFLIGHT] ── Exchange CEX ───────────────────────────────────
 * [PREFLIGHT]   ✅  CEX_API             OKX | Margem USDT: $2,500.00
 * [PREFLIGHT]   ✅  CEX_LEVERAGE        ETH-USDT-SWAP 1x cross + hedge mode ✅
 * [PREFLIGHT]   ⚠️  TAKER_FEE           OKX: 0.0500%
 * [PREFLIGHT] ── Carteira DEX ───────────────────────────────────
 * [PREFLIGHT]   ✅  WALLET_HEALTH       0xABCD | ETH gas: 0.053 ETH ✅ | USDC DEX: não exigido (PERP-only)
 * [PREFLIGHT] ── Pares ─────────────────────────────────────────
 * [PREFLIGHT]   ⚠️  PAIR_VIABILITY      ETH-USDC  [PERP] spread=0.03% floor=0.18% ❌  Margem USDT: $200 (2× trade)
 * [PREFLIGHT]   ✅  PAIR_VIABILITY      LINK-USDC [PERP] spread=0.15% floor=0.12% ✅  Margem USDT: $100 (2× trade)
 * [PREFLIGHT] ── Reconciliação ────────────────────────────────
 * [PREFLIGHT]   ✅  ORPHAN_HEDGE        nenhuma posição órfã
 * [PREFLIGHT] ══════════════════════════════════════════════════
 * [PREFLIGHT]   ✅  Todas as verificações críticas passaram. Bot iniciando.
 * [PREFLIGHT] ══════════════════════════════════════════════════
 * ```
 */
@Component
@Order(1)
class StartupHealthCheck(
    private val checks:         List<PreflightCheck>,
    private val reconciliation: HedgeReconciliationService,
    private val nonceManager:   NonceManager,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(StartupHealthCheck::class.java)

    /** Agrupa checks em seções lógicas para exibição estruturada.
     *  Checks não mapeados aparecem em "Outros". */
    private val CHECK_SECTIONS = linkedMapOf(
        "Conectividade"  to listOf("RPC_CONNECTIVITY", "PRICE_FEED"),
        "Exchange CEX"   to listOf("CEX_API", "CEX_LEVERAGE", "TAKER_FEE"),
        "Carteira DEX"   to listOf("WALLET_HEALTH"),
        "Pares"          to listOf("PAIR_VIABILITY"),
        "Reconciliação"  to listOf("ORPHAN_HEDGE"),
    )

    private val BORDER = "══════════════════════════════════════════════════"
    private val DIVIDER = "──────────────────────────────────────────────────"

    override fun run(args: ApplicationArguments) {
        val results = checks.map { check ->
            runCatching { check.run() }.getOrElse { e ->
                CheckResult(check.name, false, "Exceção: ${e.message}", check.severity)
            }
        }

        val orphanResult = checkOrphanedHedge()
        val allResults   = results + orphanResult
        val totalChecks  = allResults.size

        log.info("[PREFLIGHT] $BORDER")
        log.info("[PREFLIGHT]   arb-engine | {} checks executados", totalChecks)
        log.info("[PREFLIGHT] $BORDER")

        // Agrupa resultados por nome para lookup
        val resultsByName = allResults.groupBy { it.checkName }

        // Exibe checks em seções, respeitando a ordem do mapa
        val printedNames = mutableSetOf<String>()
        for ((section, checkNames) in CHECK_SECTIONS) {
            val sectionResults = checkNames.flatMap { resultsByName[it] ?: emptyList() }
            if (sectionResults.isEmpty()) continue

            log.info("[PREFLIGHT] ── {} $DIVIDER", section.padEnd(16))
            for (result in sectionResults) {
                printedNames += result.checkName
                printCheckResult(result)
            }
        }

        // Checks não mapeados (failsafe)
        val unmapped = allResults.filter { it.checkName !in printedNames }
        if (unmapped.isNotEmpty()) {
            log.info("[PREFLIGHT] ── Outros $DIVIDER")
            unmapped.forEach { printCheckResult(it) }
        }

        log.info("[PREFLIGHT] $BORDER")

        val criticalFailed = results.filter { !it.passed && it.severity == CheckSeverity.CRITICAL }
        if (criticalFailed.isNotEmpty()) {
            log.error("[PREFLIGHT]   ❌  {} check(s) crítico(s) falharam: {}",
                criticalFailed.size,
                criticalFailed.joinToString(", ") { it.checkName })
            log.info("[PREFLIGHT] $BORDER")
            throw IllegalStateException(
                "[PREFLIGHT] Bot não iniciou — ${criticalFailed.size} check(s) crítico(s) falharam: " +
                criticalFailed.joinToString(", ") { it.checkName }
            )
        }

        log.info("[PREFLIGHT]   ✅  Todas as verificações críticas passaram. Bot iniciando.")
        log.info("[PREFLIGHT] $BORDER")

        // Inicializa NonceManager após preflight checks passarem (garante RPC disponível)
        try {
            nonceManager.initialize()
        } catch (e: Exception) {
            log.error("[PREFLIGHT] Falha ao inicializar NonceManager: {} — bot continuará com lazy init", e.message)
        }
    }

    /**
     * Emite o resultado de um check, desdobrando mensagens multiline em linhas separadas.
     * O [CheckResult.message] do PAIR_VIABILITY usa `\n` para separar um resultado por par.
     */
    private fun printCheckResult(result: CheckResult) {
        val icon = when {
            result.severity == CheckSeverity.WARNING -> "⚠️ "
            result.passed   -> "✅ "
            else            -> "❌ "
        }
        val nameCol = result.checkName.padEnd(18)

        val lines = result.message.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size <= 1) {
            // Linha única — formato padrão
            val logLine = "$icon $nameCol ${lines.firstOrNull() ?: ""}"
            if (result.passed || result.severity == CheckSeverity.WARNING)
                log.info("[PREFLIGHT]   {}", logLine)
            else
                log.error("[PREFLIGHT]   {}", logLine)
        } else {
            // Primeira linha: nome + summary
            val summaryLine = "$icon $nameCol ${lines.first()}"
            if (result.passed || result.severity == CheckSeverity.WARNING)
                log.info("[PREFLIGHT]   {}", summaryLine)
            else
                log.error("[PREFLIGHT]   {}", summaryLine)

            // Linhas subsequentes: detalhes por par (ex: PAIR_VIABILITY)
            for (detail in lines.drop(1)) {
                if (result.passed || result.severity == CheckSeverity.WARNING)
                    log.info("[PREFLIGHT]   {}  {}", " ".repeat(nameCol.length + 3), detail)
                else
                    log.error("[PREFLIGHT]   {}  {}", " ".repeat(nameCol.length + 3), detail)
            }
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
