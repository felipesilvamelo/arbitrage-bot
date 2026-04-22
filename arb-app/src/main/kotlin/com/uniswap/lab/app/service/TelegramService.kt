package com.uniswap.lab.app.service

import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import com.uniswap.lab.core.service.TelegramNotifier
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Service
class TelegramService(
    @Value("\${telegram.bot-token:}") private val botToken: String,
    @Value("\${telegram.chat-id:}")   private val chatId:   String,
) : TelegramNotifier {
    private val log          = LoggerFactory.getLogger(TelegramService::class.java)
    private val rest         = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)   // 5s — evita bloquear o pool @Async se Telegram estiver fora
        setReadTimeout(10_000)     // 10s — timeout para receber resposta da API
    })
    private val timestampFmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    @Async
    override fun sendTradeNotification(
        side:     String,
        amount:   BigDecimal,           // volume em USD
        deltaUsd: BigDecimal,           // P&L em USD (positivo = lucro, negativo = perda)
        totalUsd: BigDecimal,           // patrimônio total em USD
        txHash:   String,
        gainPct:  BigDecimal?,           // P&L portfólio desde o início (%)
        dexUsd:   BigDecimal,           // valor da perna DEX (base + USDC)
        cexUsd:   BigDecimal,           // valor da perna CEX
    ) {
        if (botToken.isBlank() || chatId.isBlank()) {
            log.warn("[TELEGRAM] Credenciais não encontradas. Verifique se as chaves estão no application.yml (profile default)")
            return
        }

        val text = buildMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct, dexUsd, cexUsd)

        try {
            val url  = "https://api.telegram.org/bot$botToken/sendMessage"
            val body = mapOf(
                "chat_id"    to chatId,
                "text"       to text,
                "parse_mode" to "HTML",
            )
            rest.postForObject(url, body, Map::class.java)
            log.info("[TELEGRAM] Notificação enviada! P&L: \${}", deltaUsd.toPlainString())
        } catch (ex: Exception) {
            log.error("[TELEGRAM] Erro fatal ao enviar: {}", ex.message)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Listener de eventos de alerta (split fill, self-arb, CEX esgotada)
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Envia alertas de Telegram para eventos de risco publicados pelo [HedgedExecutionService]:
     *  - SPLIT_FILL  → DEX confirmado mas CEX não preenchida
     *  - selfArbDetected → fill CEX divergiu >2% do mercado imediato
     *  - cexExhausted → todos os retries CEX esgotados sem fill
     */
    @Async
    @EventListener
    fun onTradeResultAlert(event: TradeResultEvent) {
        val side = when {
            event.status == TradeStatus.SPLIT_FILL ->
                "HEDGE_SPLIT_FILL[${event.pairId}/${event.direction.label}]"
            event.selfArbDetected ->
                "SELF_ARB_ALERT[${event.pairId}/${event.direction.label}]"
            event.cexExhausted ->
                "HEDGE_CEX_EXHAUSTED[${event.pairId}/${event.direction.cexSide}]"
            else -> return
        }
        val txHash = event.dexTxHash ?: "CEX:${event.cexOrderId ?: "N/A"}"
        sendTradeNotification(
            side     = side,
            amount   = event.sizeBase.setScale(6, RoundingMode.HALF_UP),
            deltaUsd = BigDecimal.ZERO,
            totalUsd = BigDecimal.ZERO,
            txHash   = txHash,
        )
    }

    /**
     * Envia alerta operacional genérico (margem baixa, kill-switch, etc.).
     *
     * Disparado por listeners de risco como
     * [com.uniswap.lab.core.risk.MarginAlertListener] (Onda 2 — leverage 2x).
     */
    @Async
    override fun sendOperationalAlert(severity: String, title: String, body: String) {
        if (botToken.isBlank() || chatId.isBlank()) {
            log.warn("[TELEGRAM] Credenciais ausentes — alerta {} suprimido: {}", severity, title)
            return
        }
        val emoji = when (severity.uppercase()) {
            "CRITICAL" -> "🚨"
            "WARNING"  -> "⚠️"
            else        -> "ℹ️"
        }
        val timestamp = LocalDateTime.now().format(timestampFmt)
        val text = """
            $emoji <b>${severity.uppercase()}</b> — $title
            🕐 <i>$timestamp</i>

            $body
        """.trimIndent()
        try {
            val url  = "https://api.telegram.org/bot$botToken/sendMessage"
            val body = mapOf("chat_id" to chatId, "text" to text, "parse_mode" to "HTML")
            rest.postForObject(url, body, Map::class.java)
            log.info("[TELEGRAM] Alerta operacional enviado: {} — {}", severity, title)
        } catch (ex: Exception) {
            log.error("[TELEGRAM] Falha ao enviar alerta operacional: {}", ex.message)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Roteamento por tipo de evento
    // ──────────────────────────────────────────────────────────────────────────

    private fun buildMessage(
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
            side.startsWith("HEDGE_SUCCESS")  -> buildSuccessMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct, timestamp, dexUsd, cexUsd)
            side.startsWith("REBALANCE")      -> buildRebalanceMessage(side, amount, totalUsd, txHash, timestamp)
            else                              -> buildAlertMessage(side, amount, txHash, timestamp)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Templates
    // ──────────────────────────────────────────────────────────────────────────

    /** Trade de arbitragem executado com sucesso nas duas pernas (DEX + CEX). */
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

        // Breakdown por perna — exibido quando os valores forem fornecidos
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

        return """
            ✅ <b>TRADE CONFIRMADO</b>
            🕐 <i>$timestamp</i>

            🔹 <b>Par/Direção:</b> ${formatSide(side)}
            🔹 <b>Volume:</b> $${amount.fmt(2)}

            $emoji <b>P&amp;L:</b> $trend $sign$${deltaUsd.abs().fmt(4)}$breakdownLine$pctLine

            $txLine
        """.trimIndent()
    }

    /** Rebalanceamento de carteira (apenas CEX, sem hedge DEX). */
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

    /** Falha de hedge ou evento de recuperação (orphan, split, exhausted). */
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

    /** Formata BigDecimal com escala fixa e sem notação científica. */
    private fun BigDecimal.fmt(scale: Int): String =
        setScale(scale, RoundingMode.HALF_UP).toPlainString()

    /**
     * Gera a linha de link da transação.
     * Somente gera link clicável do Basescan quando o hash é um tx real
     * (não "N/A" nem referências CEX do tipo "CEX:orderId").
     */
    private fun txHashLine(txHash: String): String =
        if (txHash.isNotBlank() && txHash != "N/A" && !txHash.startsWith("CEX:"))
            "🔗 <a href='https://basescan.org/tx/$txHash'>Ver no Basescan</a>"
        else
            "🔗 <b>Ref:</b> <code>$txHash</code>"

    /**
     * Transforma o label do lado para leitura mais clara, mapeando a direção DEX +
     * a perna CEX correspondente para semântica de Perpétuos.
     *
     * Ex.: "HEDGE_SUCCESS[ETH-USDC/BUY]" → "HEDGE SUCCESS [ETH-USDC/BUY DEX · SHORT CEX]"
     *       "HEDGE_SUCCESS[ETH-USDC/SELL]" → "HEDGE SUCCESS [ETH-USDC/SELL DEX · LONG CEX]"
     */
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
