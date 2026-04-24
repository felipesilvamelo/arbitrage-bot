package com.uniswap.lab.app.service.alert

import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Component
class AlertMessageBuilder {

    private val timestampFmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    fun buildTradeMessage(
        side:     String,
        amount:   BigDecimal,
        deltaUsd: BigDecimal,
        totalUsd: BigDecimal,
        txHash:   String,
        gainPct:  BigDecimal?,
        dexUsd:   BigDecimal,
        cexUsd:   BigDecimal,
    ): String {
        val timestamp = LocalDateTime.now().format(timestampFmt)
        return when {
            side.startsWith("HEDGE_SUCCESS")  || side.startsWith("SHADOW_HEDGE_SUCCESS") ->
                buildSuccessMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct, timestamp, dexUsd, cexUsd)
            side.startsWith("POSITION_CLOSED") ->
                buildSuccessMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct, timestamp, dexUsd, cexUsd)
            side.startsWith("REBALANCE") ->
                buildRebalanceMessage(side, amount, totalUsd, txHash, timestamp)
            else ->
                buildAlertMessage(side, amount, txHash, timestamp)
        }
    }

    fun buildOperationalMessage(severity: String, title: String, body: String): String {
        val emoji = when (severity.uppercase()) {
            "CRITICAL" -> "🚨"
            "WARNING"  -> "⚠️"
            else        -> "ℹ️"
        }
        val timestamp = LocalDateTime.now().format(timestampFmt)
        return """
            $emoji <b>${severity.uppercase()}</b> — $title
            🕐 <i>$timestamp</i>

            $body
        """.trimIndent()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Templates
    // ──────────────────────────────────────────────────────────────────────────

    private fun buildSuccessMessage(
        side:      String,
        amount:    BigDecimal,
        deltaUsd:  BigDecimal,
        totalUsd:  BigDecimal,
        txHash:    String,
        gainPct:   BigDecimal?,
        timestamp: String,
        dexUsd:    BigDecimal,
        cexUsd:    BigDecimal,
    ): String {
        val emoji   = if (deltaUsd >= BigDecimal.ZERO) "✅" else "⚠️"
        val trend   = if (deltaUsd >= BigDecimal.ZERO) "GANHO" else "PERDA"
        val sign    = if (deltaUsd >= BigDecimal.ZERO) "+" else ""
        val pctSign = if (gainPct != null && gainPct >= BigDecimal.ZERO) "+" else ""

        val pctLine = if (gainPct != null)
            "\n📈 <b>Portfólio desde início:</b> $pctSign${gainPct.fmt(4)}%"
        else ""

        val breakdownLine = if (dexUsd > BigDecimal.ZERO || cexUsd > BigDecimal.ZERO) {
            val prevTotal = totalUsd.subtract(deltaUsd)
            val varSign   = if (deltaUsd >= BigDecimal.ZERO) "+" else ""
            "\n\n💎 <b>DEX:</b>   \$${dexUsd.fmt(2)}" +
            "\n🏦 <b>CEX:</b>   \$${cexUsd.fmt(2)}" +
            "\n💰 <b>Total:</b> \$${totalUsd.fmt(2)}  <i>($varSign\$${deltaUsd.fmt(4)} vs ant. \$${prevTotal.fmt(2)})</i>"
        } else {
            "\n💰 <b>Patrimônio Total:</b> \$${totalUsd.fmt(2)}"
        }

        val txLine = txHashLine(txHash)
        
        val isShadow = side.contains("SHADOW")
        val headerIcon = if (isShadow) "👻" else "✅"
        val headerText = if (isShadow) "TRADE SIMULADO (SHADOW)" else "TRADE CONFIRMADO"

        return """
            $headerIcon <b>$headerText</b>
            🕐 <i>$timestamp</i>

            🔹 <b>Par/Direção:</b> ${formatSide(side)}
            🔹 <b>Volume:</b> $${amount.fmt(2)}

            $emoji <b>P&amp;L:</b> $trend $sign$${deltaUsd.abs().fmt(4)}$breakdownLine$pctLine

            $txLine
        """.trimIndent()
    }

    private fun buildRebalanceMessage(
        side:      String,
        amount:    BigDecimal,
        totalUsd:  BigDecimal,
        txHash:    String,
        timestamp: String,
    ): String {
        val action = if (side.startsWith("REBALANCE_SELL")) "VENDA" else "COMPRA"
        return """
            ⚖️ <b>REBALANCEAMENTO — $action</b>
            🕐 <i>$timestamp</i>

            🔹 <b>Par:</b> ${formatSide(side)}
            🔹 <b>Valor:</b> $${amount.fmt(2)}
            💰 <b>Patrimônio Total:</b> $${totalUsd.fmt(2)}

            🔗 <b>Ref:</b> <code>$txHash</code>
        """.trimIndent()
    }

    private fun buildAlertMessage(
        side:      String,
        amount:    BigDecimal,
        txHash:    String,
        timestamp: String,
    ): String {
        val isCritical = side.startsWith("HEDGE_ORPHAN_REVERSE_FAILED") ||
                         side.startsWith("HEDGE_CEX_EXHAUSTED")
        val header = if (isCritical) "🚨 <b>ALERTA CRÍTICO</b>" else "⚠️ <b>FALHA DE HEDGE</b>"
        return """
            $header
            🕐 <i>$timestamp</i>

            🔹 <b>Evento:</b> ${formatSide(side)}
            🔹 <b>Tamanho:</b> ${amount.fmt(6)}

            🔗 <b>Ref:</b> <code>$txHash</code>
        """.trimIndent()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────────

    private fun BigDecimal.fmt(scale: Int): String =
        setScale(scale, RoundingMode.HALF_UP).toPlainString()

    private fun txHashLine(txHash: String): String =
        if (txHash.isNotBlank() && txHash != "N/A" && !txHash.startsWith("CEX:"))
            "🔗 <a href='https://basescan.org/tx/$txHash'>Ver no Basescan</a>"
        else
            "🔗 <b>Ref:</b> <code>$txHash</code>"

    private fun formatSide(side: String): String {
        val idx = side.indexOf('[')
        val prefix = if (idx > 0) side.substring(0, idx).replace('_', ' ') else side.replace('_', ' ')
        val suffix = if (idx > 0) {
            side.substring(idx)
                .replace("/BUY]",  "/BUY DEX · SHORT CEX]")
                .replace("/SELL]", "/SELL DEX · LONG CEX]")
        } else ""
        return if (suffix.isNotEmpty()) "$prefix $suffix" else prefix
    }
}
