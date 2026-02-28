package com.uniswap.lab.core.dashboard

import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Scheduled terminal dashboard — redraws on demand using ANSI escape codes.
 *
 * Lê saldos exclusivamente do cache atômico do [InventoryService] (populado por
 * [InventoryService.refreshBalances] antes de cada [render]).
 * Isso garante que ETH, USDC e preço CEX venham do **mesmo** snapshot RPC,
 * eliminando o bug de "Patrimônio Atual -19%" causado por leituras desincronizadas.
 *
 * Output example:
 *
 *   ╔══════════════════════════════════════════════╗
 *   ║      UNISWAP ARB-ENGINE  ·  12:34:56        ║
 *   ╠══════════════════════════════════════════════╣
 *   ║  Opportunities detected :           42       ║
 *   ║  Average latency (ms)   :            3       ║
 *   ║  Patrimônio Atual       :  0.10000000 ETH   ║
 *   ╚══════════════════════════════════════════════╝
 */
@Component
class DashboardTUI(
    private val metrics:   ArbitrageMetrics,
    private val inventory: InventoryService,
    private val priceFeed: PriceFeed,
    @Value("\${arbitrage.rebalance.enabled:false}")
    private val rebalanceEnabled: Boolean,
) {
    private val log    = LoggerFactory.getLogger(DashboardTUI::class.java)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    // ANSI color codes
    private val red    = "\u001B[31m"
    private val yellow = "\u001B[33m"
    private val green  = "\u001B[32m"
    private val reset  = "\u001B[0m"

    // Gas Tank thresholds (mirrors GAS_RESERVE_CRITICAL in EthArbEngine)
    private val GAS_FULL     = BigDecimal("0.1")
    private val GAS_LOW      = BigDecimal("0.02")
    private val GAS_CRITICAL = BigDecimal("0.005")

    @PostConstruct
    fun init() = render()

    /**
     * Redesenha o dashboard lendo saldos do cache atômico do [InventoryService].
     *
     * IMPORTANTE: chame [InventoryService.refreshBalances] antes deste método
     * para garantir que o cache reflita o estado pós-trade mais recente.
     * Cálculo de patrimônio: ETH_cached + (USDC_cached / CEX_price)
     */
    fun render() {
        val now       = LocalTime.now().format(timeFmt)
        val trades    = metrics.totalTrades.get()
        val latency   = metrics.avgLatencyMs()
        val usdcSkips = metrics.buySkipsUsdc.get()
        val lastReq   = metrics.lastRequiredUsdc()

        // ── Leitura do cache atômico (mesmo snapshot de refreshBalances) ──────
        val balanceEth  = inventory.cachedEthBalance
        val balanceUsdc = inventory.cachedUsdcBalance

        // ANSI: clear screen + move cursor to top-left
        print("\u001B[2J\u001B[H")

        println(buildString {
            val w      = 48
            val border = "═".repeat(w)

            fun pad(label: String, value: String): String {
                val content = "  %-27s: %14s  ".format(label, value)
                return "║${content}║"
            }

            fun padColored(label: String, value: String, color: String): String {
                val content = "  %-27s: %14s  ".format(label, value)
                return "║${color}${content}${reset}║"
            }

            appendLine("╔${border}╗")
            val title  = "UNISWAP ARB-ENGINE  ·  $now"
            val padded = title.padStart((w + title.length) / 2).padEnd(w)
            appendLine("║${padded}║")
            appendLine("╠${border}╣")
            appendLine(pad("Opportunities detected", trades.toString()))
            appendLine(pad("Average latency (ms)", latency.toString()))
            appendLine(padColored("Strategy", "Accumulator/0.15%", green))
            appendLine("╠${border}╣")

            // ── Patrimônio total em ETH ────────────────────────────────────────
            // Cálculo: ETH_cached + (USDC_cached / CEX_price)
            // Ambos os saldos vêm do mesmo snapshot de refreshBalances().
            val cexPrice   = priceFeed.getLatestPrice()
            val initTotal  = metrics.initialTotalEth.get()

            val currentTotal: BigDecimal? =
                if (cexPrice != null && cexPrice > BigDecimal.ZERO)
                    balanceEth
                        .add(balanceUsdc.divide(cexPrice, 8, RoundingMode.HALF_UP))
                        .setScale(8, RoundingMode.HALF_UP)
                else null

            appendLine(pad("Patrimônio Inicial",
                initTotal?.toPlainString()?.let { "$it ETH" } ?: "--"))
            appendLine(pad("Patrimônio Atual",
                currentTotal?.toPlainString()?.let { "$it ETH" } ?: "--"))

            if (initTotal != null && initTotal > BigDecimal.ZERO && currentTotal != null) {
                val delta = currentTotal.subtract(initTotal).setScale(8, RoundingMode.HALF_UP)
                val sign  = if (delta >= BigDecimal.ZERO) "+" else ""
                val color = if (delta >= BigDecimal.ZERO) green else red
                val pct   = delta.divide(initTotal, 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal("100"))
                    .setScale(4, RoundingMode.HALF_UP)
                appendLine(padColored("Variação Líquida (Δ)", "${sign}${delta.toPlainString()} ETH", color))
                appendLine(padColored("Variação Líquida (%)", "${sign}${pct.toPlainString()}%", color))
            } else {
                appendLine(pad("Variação Líquida (Δ)", "--"))
                appendLine(pad("Variação Líquida (%)", "--"))
            }

            appendLine(formatGasTankLine(balanceEth))
            val rebalLabel = if (rebalanceEnabled) "ENABLED" else "DISABLED"
            val rebalColor = if (rebalanceEnabled) green else yellow
            appendLine(padColored("Rebalance", rebalLabel, rebalColor))
            appendLine("╠${border}╣")
            if (usdcSkips > 0L) {
                val reqDisplay = "\$${lastReq.setScale(2, RoundingMode.HALF_UP).toPlainString()} USDC"
                appendLine(padColored("BUY ignorados (s/ USDC)", usdcSkips.toString(), yellow))
                appendLine(padColored("USDC necessario (ultimo)", reqDisplay, yellow))
            } else {
                appendLine(pad("BUY ignorados (s/ USDC)", "0"))
                appendLine(pad("USDC necessario (ultimo)", "--"))
            }
            append("╚${border}╝")
        })

        println()
    }

    /**
     * Barra de progresso colorida para o nível de ETH disponível para gás.
     *   [██████] OK    → verde  (≥ 0.02 ETH)
     *   [███░░░] LOW   → amarelo (≥ 0.005 ETH)
     *   [█░░░░░] CRIT  → vermelho (< 0.005 ETH) — Modo de Reabastecimento ativo
     *
     * [balanceEth] = ZERO significa nenhum dado disponível ainda (cache não populado).
     */
    private fun formatGasTankLine(balanceEth: BigDecimal): String {
        val label = "Gas Tank"
        if (balanceEth <= BigDecimal.ZERO) {
            val content = "  %-27s: %14s  ".format(label, "[------] N/A")
            return "║${yellow}${content}${reset}║"
        }
        val rawPct = balanceEth.divide(GAS_FULL, 4, RoundingMode.HALF_UP)
        val pct    = when {
            rawPct > BigDecimal.ONE  -> BigDecimal.ONE
            rawPct < BigDecimal.ZERO -> BigDecimal.ZERO
            else                     -> rawPct
        }
        val filled  = pct.multiply(BigDecimal("6")).setScale(0, RoundingMode.HALF_UP).toInt()
        val bar     = "${"█".repeat(filled)}${"░".repeat(6 - filled)}"
        val (status, color) = when {
            balanceEth < GAS_CRITICAL -> "CRIT" to red
            balanceEth < GAS_LOW      -> "LOW"  to yellow
            else                      -> "OK"   to green
        }
        val content = "  %-27s: %14s  ".format(label, "[$bar] $status")
        return "║${color}${content}${reset}║"
    }
}
