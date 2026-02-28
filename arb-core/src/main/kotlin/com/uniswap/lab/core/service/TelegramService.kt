package com.uniswap.lab.core.service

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
) {
    private val log = LoggerFactory.getLogger(TelegramService::class.java)
    private val rest = RestTemplate()

    @Async
    fun sendTradeNotification(
        side:         String,
        amount:       BigDecimal,
        deltaEth:     BigDecimal, // Atualizado: Agora recebe a variação em ETH
        totalEth:     BigDecimal, // Patrimônio atualizado
        txHash:       String,
    ) {
        // Mudado para log.warn para você ver no console se as chaves estão vindo vazias
        if (botToken.isBlank() || chatId.isBlank()) {
            log.warn("[TELEGRAM] Credenciais não encontradas. Verifique se as chaves estão no application.yml (profile default)")
            return
        }

        val text = buildMessage(side, amount, deltaEth, totalEth, txHash)

        try {
            val url  = "https://api.telegram.org/bot$botToken/sendMessage"
            val body = mapOf(
                "chat_id"    to chatId,
                "text"       to text,
                "parse_mode" to "HTML",
            )
            rest.postForObject(url, body, Map::class.java)
            log.info("[TELEGRAM] Notificação enviada! Delta: {} ETH", deltaEth.toPlainString())
        } catch (ex: Exception) {
            log.error("[TELEGRAM] Erro fatal ao enviar: {}", ex.message)
        }
    }

    private fun buildMessage(
        side:      String,
        amount:    BigDecimal,
        deltaEth:  BigDecimal,
        totalEth:  BigDecimal,
        txHash:    String,
    ): String {
        val emoji = if (deltaEth >= BigDecimal.ZERO) "✅" else "⚠️"
        val trend = if (deltaEth >= BigDecimal.ZERO) "GANHO" else "PERDA"

        return """
            🚀 <b>TRADE CONFIRMADO (BASE)</b>

            🔹 <b>Lado:</b> $side
            🔹 <b>Volume:</b> ${amount.toPlainString()} ETH

            $emoji <b>Resultado:</b> $trend de ${deltaEth.toPlainString()} ETH
            💰 <b>Patrimônio Total:</b> ${totalEth.toPlainString()} ETH

            🔗 <a href='https://basescan.org/tx/$txHash'>Ver no Basescan</a>
        """.trimIndent()
    }
}
