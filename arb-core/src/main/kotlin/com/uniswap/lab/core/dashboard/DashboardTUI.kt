package com.uniswap.lab.core.dashboard

import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.exchange.CexInventoryService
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
 *   ║  Trades executados       :           42      ║
 *   ║  Latência média (ms)     :            3      ║
 *   ║  Modo                    :  HEDGE / AGGR.    ║
 *   ╠══════════════════════════════════════════════╣
 *   ║  Lucro Acumulado (USD)   :         +$0.42    ║
 *   ╚══════════════════════════════════════════════╝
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

    // ANSI color codes
    private val red    = "\u001B[31m"
    private val yellow = "\u001B[33m"
    private val green  = "\u001B[32m"
    private val reset  = "\u001B[0m"

    // Gas Tank thresholds (mirrors GAS_RESERVE_ETH in EthArbEngine)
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
     *
     * Seções:
     *  1. Status geral (trades, latência, modo HEDGE)
     *  2. P&L hedgeado (lucro acumulado, último trade, ok/falhas)
     *  3. Patrimônio DEX (ETH_wallet + USDC_wallet / price)
     *  4. Saldos CEX
     *  5. Skips DEX_BUY por USDC insuficiente
     */
    fun render() {
        val now       = LocalTime.now().format(timeFmt)
        val trades    = metrics.totalTrades.get()
        val latency   = metrics.avgLatencyMs()
        val usdcSkips = metrics.buySkipsUsdc.get()
        val lastReq   = metrics.lastRequiredUsdc()
        val profile   = inventory.getCurrentProfileId().uppercase()

        // ── Cache atômico DEX ─────────────────────────────────────────────────
        val balanceEth  = inventory.cachedEthBalance
        val balanceUsdc = inventory.cachedUsdcBalance

        // ── P&L hedge ─────────────────────────────────────────────────────────
        val totalProfit = metrics.totalNetProfitUsd()
        val lastProfit  = metrics.lastNetProfitUsd()
        val hedgeOk     = metrics.hedgeSuccesses.get()
        val hedgeFail   = metrics.hedgeFailures.get()

        // ── CEX snapshot ──────────────────────────────────────────────────────
        val cexSnap = cexInventory.snapshot()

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

            fun sign(v: BigDecimal) = if (v >= BigDecimal.ZERO) "+" else ""
            fun pnlColor(v: BigDecimal) = if (v >= BigDecimal.ZERO) green else red

            // ── 1. Header ────────────────────────────────────────────────────
            appendLine("╔${border}╗")
            val title  = "UNISWAP ARB-ENGINE  ·  $now"
            val padded = title.padStart((w + title.length) / 2).padEnd(w)
            appendLine("║${padded}║")
            appendLine("╠${border}╣")

            // ── 2. Status geral ───────────────────────────────────────────────
            appendLine(pad("Trades disparados", trades.toString()))
            appendLine(pad("Latência média (ms)", latency.toString()))
            appendLine(padColored("Modo", "HEDGE / $profile", green))

            // ── 3. P&L hedge ──────────────────────────────────────────────────
            appendLine("╠${border}╣")
            val totalStr = "${sign(totalProfit)}\$${totalProfit.setScale(2, RoundingMode.HALF_UP).toPlainString()}"
            appendLine(padColored("Lucro Acumulado (USD)", totalStr, pnlColor(totalProfit)))

            val lastStr = if (hedgeOk == 0L) "--"
                          else "${sign(lastProfit)}\$${lastProfit.setScale(2, RoundingMode.HALF_UP).toPlainString()}"
            appendLine(padColored("Último Trade P&L (USD)", lastStr,
                if (hedgeOk == 0L) reset else pnlColor(lastProfit)))

            appendLine(pad("Hedge OK / Falhas", "$hedgeOk / $hedgeFail"))

            // ── 4. Patrimônio DEX ─────────────────────────────────────────────
            // Delta usa SEMPRE o mesmo preço atual para ambos os lados, eliminando
            // o artefato de variação do ETH entre startup e agora.
            //   ERRADO: initTotal@P₀  vs  currentTotal@P₁  →  ruído de preço
            //   CERTO:  (E₀+U₀/P₁)   vs  (E₁+U₁/P₁)      →  P&L puro de trading
            appendLine("╠${border}╣")
            val cexPrice    = priceFeed.getLatestPrice()
            val initTotalRef = metrics.initialTotalEth.get()
            val initEth      = metrics.initialEthBalance.get()
            val initUsdc     = metrics.initialUsdcBalance.get()

            val currentTotal: BigDecimal? =
                if (cexPrice != null && cexPrice > BigDecimal.ZERO)
                    balanceEth
                        .add(balanceUsdc.divide(cexPrice, 8, RoundingMode.HALF_UP))
                        .setScale(8, RoundingMode.HALF_UP)
                else null

            val initialAtCurrentPrice: BigDecimal? =
                if (cexPrice != null && cexPrice > BigDecimal.ZERO && initEth != null && initUsdc != null)
                    initEth.add(initUsdc.divide(cexPrice, 8, RoundingMode.HALF_UP))
                        .setScale(8, RoundingMode.HALF_UP)
                else null

            appendLine(pad("Patrimônio Inicial (DEX)", initTotalRef?.toPlainString()?.let { "$it ETH" } ?: "--"))
            appendLine(pad("Patrimônio Atual (DEX)",   currentTotal?.toPlainString()?.let { "$it ETH" } ?: "--"))

            if (initialAtCurrentPrice != null && initialAtCurrentPrice > BigDecimal.ZERO && currentTotal != null) {
                val delta = currentTotal.subtract(initialAtCurrentPrice).setScale(8, RoundingMode.HALF_UP)
                val pct   = delta.divide(initialAtCurrentPrice, 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal("100"))
                    .setScale(4, RoundingMode.HALF_UP)
                appendLine(padColored("P&L Trading (Δ)", "${sign(delta)}${delta.toPlainString()} ETH", pnlColor(delta)))
                appendLine(padColored("P&L Trading (%)", "${sign(pct)}${pct.toPlainString()}%", pnlColor(pct)))
            } else {
                appendLine(pad("P&L Trading (Δ)", "--"))
                appendLine(pad("P&L Trading (%)", "--"))
            }

            appendLine(formatGasTankLine(balanceEth))

            // ── 5. Saldos CEX ─────────────────────────────────────────────────
            if (cexSnap != null) {
                appendLine("╠${border}╣")
                appendLine(pad("CEX ETH", "${cexSnap.ethBalance.setScale(6, RoundingMode.HALF_UP)} ETH"))
                appendLine(pad("CEX USDC", "\$${cexSnap.usdBalance.setScale(2, RoundingMode.HALF_UP).toPlainString()}"))
            }

            // ── 6. Patrimônio consolidado (DEX + CEX) ─────────────────────────
            // P&L calculado com o MESMO preço atual nos dois lados (elimina ruído de preço).
            // Formula: totalAtual = (ethDEX + usdcDEX/P) + (ethCEX + usdcCEX/P)
            //          totalInicial = (ethDEX₀ + usdcDEX₀/P) + (ethCEX₀ + usdcCEX₀/P)
            val initCexEth  = metrics.initialCexEthBalance.get()
            val initCexUsdc = metrics.initialCexUsdcBalance.get()

            appendLine("╠${border}╣")
            if (cexPrice != null && cexPrice > BigDecimal.ZERO && cexSnap != null) {
                val cexCurrentEth = cexSnap.ethBalance
                    .add(cexSnap.usdBalance.divide(cexPrice, 8, RoundingMode.HALF_UP))
                    .setScale(8, RoundingMode.HALF_UP)

                val totalCurrent = (currentTotal ?: BigDecimal.ZERO).add(cexCurrentEth)
                    .setScale(8, RoundingMode.HALF_UP)

                appendLine(pad("Total (DEX+CEX)", "${totalCurrent.toPlainString()} ETH"))

                if (initialAtCurrentPrice != null && initCexEth != null && initCexUsdc != null) {
                    val cexInitialAtCurrentPrice = initCexEth
                        .add(initCexUsdc.divide(cexPrice, 8, RoundingMode.HALF_UP))
                        .setScale(8, RoundingMode.HALF_UP)
                    val totalInitial = initialAtCurrentPrice.add(cexInitialAtCurrentPrice)
                        .setScale(8, RoundingMode.HALF_UP)

                    if (totalInitial > BigDecimal.ZERO) {
                        val delta = totalCurrent.subtract(totalInitial).setScale(8, RoundingMode.HALF_UP)
                        val pct   = delta.divide(totalInitial, 6, RoundingMode.HALF_UP)
                            .multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)
                        appendLine(padColored("P&L Total (Δ)", "${sign(delta)}${delta.toPlainString()} ETH", pnlColor(delta)))
                        appendLine(padColored("P&L Total (%)", "${sign(pct)}${pct.toPlainString()}%", pnlColor(pct)))
                    } else {
                        appendLine(pad("P&L Total (Δ)", "--"))
                        appendLine(pad("P&L Total (%)", "--"))
                    }
                } else {
                    appendLine(pad("P&L Total (Δ)", "--"))
                    appendLine(pad("P&L Total (%)", "--"))
                }
            } else {
                appendLine(pad("Total (DEX+CEX)", "--"))
                appendLine(pad("P&L Total (Δ)", "--"))
                appendLine(pad("P&L Total (%)", "--"))
            }

            // ── 6. Skips DEX_BUY ──────────────────────────────────────────────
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
     *   [█░░░░░] CRIT  → vermelho (< 0.005 ETH)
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
