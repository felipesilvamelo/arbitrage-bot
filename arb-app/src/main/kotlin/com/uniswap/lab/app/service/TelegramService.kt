package com.uniswap.lab.app.service

import com.uniswap.lab.core.service.TelegramNotifier
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal

@Service
class TelegramService(
    @Value("\${telegram.bot-token:}") private val botToken: String,
    @Value("\${telegram.chat-id:}")   private val chatId:   String,
) : TelegramNotifier {
    private val log = LoggerFactory.getLogger(TelegramService::class.java)
    private val rest = RestTemplate()

    @Async
    override fun sendTradeNotification(
        side:     String,
        amount:   BigDecimal,           // volume em USD
        deltaUsd: BigDecimal,           // P&L em USD (positivo = lucro, negativo = perda)
        totalUsd: BigDecimal,           // patrimônio total em USD
        txHash:   String,
        gainPct:  BigDecimal?,           // P&L portfólio desde o início (%)
    ) {
        if (botToken.isBlank() || chatId.isBlank()) {
            log.warn("[TELEGRAM] Credenciais não encontradas. Verifique se as chaves estão no application.yml (profile default)")
            return
        }

        val text = buildMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct)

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

    private fun buildMessage(
        side:     String,
        amount:   BigDecimal,
        deltaUsd: BigDecimal,
        totalUsd: BigDecimal,
        txHash:   String,
        gainPct:  BigDecimal? = null,
    ): String {
        val emoji     = if (deltaUsd >= BigDecimal.ZERO) "✅" else "⚠️"
        val trend     = if (deltaUsd >= BigDecimal.ZERO) "GANHO" else "PERDA"
        val sign      = if (deltaUsd >= BigDecimal.ZERO) "+" else ""
        val pctSign   = if (gainPct != null && gainPct >= BigDecimal.ZERO) "+" else ""
        val pctLine   = if (gainPct != null)
            "\n📈 <b>Portfólio desde início:</b> $pctSign${gainPct.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString()}%"
        else ""

        return """
            🚀 <b>TRADE CONFIRMADO (BASE)</b>

            🔹 <b>Lado:</b> $side
            🔹 <b>Volume:</b> ${'$'}${amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()}

            $emoji <b>P&L:</b> $trend $sign${'$'}${deltaUsd.abs().setScale(4, java.math.RoundingMode.HALF_UP).toPlainString()}
            💰 <b>Patrimônio Total:</b> ${'$'}${totalUsd.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()}$pctLine

            🔗 <a href='https://basescan.org/tx/$txHash'>Ver no Basescan</a>
        """.trimIndent()
    }
}
