package com.uniswap.lab.core.dashboard

import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Dashboard TUI — redesenha o terminal após cada trade hedgeado.
 *
 * Chamado por [com.uniswap.lab.core.engine.HedgedExecutionService] após
 * [ArbitrageMetrics.recordHedgeTrade], garantindo que os P&L exibidos
 * já incluam o trade recém-completado (sem race condition).
 *
 * Todas as métricas de patrimônio são calculadas em USD com o MESMO preço
 * atual para inicial e atual — elimina o ruído de variação do ETH.
 *
 * Layout:
 *   ╔══╗
 *   ║  ║  Header (horário)
 *   ╠══╣
 *   ║  ║  Status operacional (trades, latência, modo)
 *   ╠══╣
 *   ║  ║  Patrimônio total USD (inicial → atual → P&L portfólio)
 *   ╠══╣
 *   ║  ║  P&L de trading (acumulado por spreads, último trade, ok/fail)
 *   ╠══╣
 *   ║  ║  Saldos DEX + CEX + Gas Tank
 *   ╠══╣
 *   ║  ║  BUY ignorados por saldo USDC insuficiente
 *   ╚══╝
 */
@Component
class DashboardTUI(
    private val metrics:      ArbitrageMetrics,
    private val inventory:    InventoryService,
    private val priceFeed:    PriceFeed,
    private val cexInventory: CexInventoryService,
) {
    private val log     = LoggerFactory.getLogger(DashboardTUI::class.java)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val red    = "\u001B[31m"
    private val yellow = "\u001B[33m"
    private val green  = "\u001B[32m"
    private val reset  = "\u001B[0m"

    private val GAS_FULL     = BigDecimal("0.1")
    private val GAS_LOW      = BigDecimal("0.02")
    private val GAS_CRITICAL = BigDecimal("0.005")

    @PostConstruct
    fun init() = render()

    fun render() {
        val now     = LocalTime.now().format(timeFmt)
        val trades  = metrics.totalTrades.get()
        val latency = metrics.avgLatencyMs()
        val profile = inventory.getCurrentProfileId().uppercase()

        val balanceEth  = inventory.cachedEthBalance
        val balanceUsdc = inventory.cachedUsdcBalance
        val cexSnap     = cexInventory.snapshot()
        val cexPrice    = priceFeed.getLatestPrice()

        print("\u001B[2J\u001B[H")

        println(buildString {
            val w      = 48
            val border = "═".repeat(w)

            fun pad(label: String, value: String) =
                "║${"  %-27s: %14s  ".format(label, value)}║"

            fun colored(label: String, value: String, color: String): String {
                val content = "  %-27s: %14s  ".format(label, value)
                return "║${color}${content}${reset}║"
            }

            fun sign(v: BigDecimal) = if (v >= BigDecimal.ZERO) "+" else ""
            fun pnlColor(v: BigDecimal) = if (v >= BigDecimal.ZERO) green else red
            fun fmtUsd(v: BigDecimal) = "\$${v.setScale(2, RoundingMode.HALF_UP).toPlainString()}"
            fun fmtPct(v: BigDecimal) = "${sign(v)}${v.setScale(4, RoundingMode.HALF_UP).toPlainString()}%"

            // ── Header ──────────────────────────────────────────────────────
            appendLine("╔${border}╗")
            val title  = "UNISWAP ARB-ENGINE  ·  $now"
            val padded = title.padStart((w + title.length) / 2).padEnd(w)
            appendLine("║${padded}║")
            appendLine("╠${border}╣")

            // ── Status operacional ───────────────────────────────────────────
            appendLine(pad("Trades disparados", trades.toString()))
            appendLine(pad("Latência média (ms)", latency.toString()))
            appendLine(colored("Modo", "HEDGE / $profile", green))

            // ── Patrimônio total em USD ──────────────────────────────────────
            // Formula: usa o MESMO preço atual para inicial e atual (sem ruído de ETH)
            //   totalUsd(t) = ethDEX(t)*P + usdcDEX(t) + ethCEX(t)*P + usdcCEX(t)
            //   deltaUsd    = totalUsd(agora) - totalUsd(inicio@P_agora)  → P&L puro de trading
            appendLine("╠${border}╣")

            val initEthDex  = metrics.initialEthBalance.get()
            val initUsdcDex = metrics.initialUsdcBalance.get()
            val initEthCex  = metrics.initialCexEthBalance.get()
            val initUsdcCex = metrics.initialCexUsdcBalance.get()

            val price = cexPrice ?: BigDecimal.ZERO

            val dexUsd: BigDecimal = if (price > BigDecimal.ZERO)
                balanceEth.multiply(price).add(balanceUsdc).setScale(2, RoundingMode.HALF_UP)
            else balanceUsdc.setScale(2, RoundingMode.HALF_UP)

            val cexUsd: BigDecimal? = if (cexSnap != null && price > BigDecimal.ZERO)
                cexSnap.ethBalance.multiply(price).add(cexSnap.usdBalance).setScale(2, RoundingMode.HALF_UP)
            else cexSnap?.usdBalance?.setScale(2, RoundingMode.HALF_UP)

            val totalCurrentUsd: BigDecimal = dexUsd.add(cexUsd ?: BigDecimal.ZERO)

            val totalInitialUsd: BigDecimal? =
                if (initEthDex != null && initUsdcDex != null && initEthCex != null && initUsdcCex != null && price > BigDecimal.ZERO)
                    initEthDex.multiply(price).add(initUsdcDex)
                        .add(initEthCex.multiply(price)).add(initUsdcCex)
                        .setScale(2, RoundingMode.HALF_UP)
                else null

            if (totalInitialUsd != null && totalInitialUsd > BigDecimal.ZERO) {
                val portfolioPl    = totalCurrentUsd.subtract(totalInitialUsd).setScale(2, RoundingMode.HALF_UP)
                val portfolioPlPct = portfolioPl.divide(totalInitialUsd, 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)

                appendLine(pad("Patrimônio Inicial (USD)", fmtUsd(totalInitialUsd)))
                appendLine(pad("Patrimônio Atual  (USD)", fmtUsd(totalCurrentUsd)))
                appendLine(colored("P&L Portfólio (USD)", "${sign(portfolioPl)}${fmtUsd(portfolioPl)}", pnlColor(portfolioPl)))
                appendLine(colored("P&L Portfólio (%)", fmtPct(portfolioPlPct), pnlColor(portfolioPlPct)))
            } else {
                appendLine(pad("Patrimônio Inicial (USD)", "--"))
                appendLine(pad("Patrimônio Atual  (USD)", fmtUsd(totalCurrentUsd)))
                appendLine(pad("P&L Portfólio (USD)", "--"))
                appendLine(pad("P&L Portfólio (%)", "--"))
            }

            // ── P&L de trading (spreads capturados) ──────────────────────────
            appendLine("╠${border}╣")
            val hedgeOk   = metrics.hedgeSuccesses.get()
            val hedgeFail = metrics.hedgeFailures.get()
            val totalProfit = metrics.totalNetProfitUsd()
            val lastProfit  = metrics.lastNetProfitUsd()

            appendLine(colored("Lucro p/ Trades (acum.)", fmtUsd(totalProfit), pnlColor(totalProfit)))

            val lastStr = if (hedgeOk == 0L) "--" else "${sign(lastProfit)}${fmtUsd(lastProfit)}"
            appendLine(colored("Último Trade", lastStr, if (hedgeOk == 0L) reset else pnlColor(lastProfit)))
            appendLine(pad("Hedge OK / Falhas", "$hedgeOk / $hedgeFail"))

            // ── Saldos DEX + CEX + Gas Tank ──────────────────────────────────
            appendLine("╠${border}╣")
            appendLine(pad("DEX · ETH", balanceEth.setScale(6, RoundingMode.HALF_UP).toPlainString()))
            appendLine(pad("DEX · USDC", "\$${balanceUsdc.setScale(2, RoundingMode.HALF_UP).toPlainString()}"))
            if (cexSnap != null) {
                appendLine(pad("CEX · ETH", cexSnap.ethBalance.setScale(6, RoundingMode.HALF_UP).toPlainString()))
                appendLine(pad("CEX · USDC", "\$${cexSnap.usdBalance.setScale(2, RoundingMode.HALF_UP).toPlainString()}"))
            } else {
                appendLine(pad("CEX · ETH", "--"))
                appendLine(pad("CEX · USDC", "--"))
            }
            appendLine(formatGasTankLine(balanceEth))

            // ── BUY ignorados por saldo USDC insuficiente ────────────────────
            appendLine("╠${border}╣")
            val buySkips   = metrics.buySkipsUsdc.get()
            val needUsdc   = metrics.lastRequiredUsdc()
            val needStr    = if (buySkips == 0L) "0 (need \$0.00)"
                             else "$buySkips (need \$${needUsdc.setScale(2, RoundingMode.HALF_UP).toPlainString()})"
            appendLine(pad("BUY Ignorados (USDC)", needStr))
            append("╚${border}╝")
        })

        println()
    }

    private fun formatGasTankLine(balanceEth: BigDecimal): String {
        val label = "Gas Tank"
        if (balanceEth <= BigDecimal.ZERO) {
            val content = "  %-27s: %14s  ".format(label, "[------] N/A")
            return "║${yellow}${content}${reset}║"
        }
        val rawPct  = balanceEth.divide(GAS_FULL, 4, RoundingMode.HALF_UP)
        val pct     = rawPct.coerceIn(BigDecimal.ZERO, BigDecimal.ONE)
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
