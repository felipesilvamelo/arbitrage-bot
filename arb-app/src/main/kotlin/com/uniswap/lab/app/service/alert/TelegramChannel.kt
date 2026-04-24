package com.uniswap.lab.app.service.alert

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate

/**
 * Canal de alerta que envia mensagens HTML via Bot API do Telegram.
 *
 * Consome diretamente o output do [AlertMessageBuilder] (HTML é o formato nativo
 * do `parse_mode=HTML` do Telegram). Credenciais ausentes suprimem o envio
 * sem derrubar o fan-out dos demais canais.
 */
@Component
class TelegramChannel(
    @Value("\${alerts.telegram.enabled:true}") override val isEnabled: Boolean,
    @Value("\${alerts.telegram.bot-token:}") private val botToken: String,
    @Value("\${alerts.telegram.chat-id:}")   private val chatId:   String,
) : AlertChannel {

    override val channelName: String = "Telegram"
    private val log = LoggerFactory.getLogger(TelegramChannel::class.java)

    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)
        setReadTimeout(10_000)
    })

    override fun send(formattedMessage: String) {
        if (!isEnabled) return
        if (botToken.isBlank() || chatId.isBlank()) {
            log.warn("[TELEGRAM] Credenciais não encontradas. Verifique se as chaves estão no application.yml")
            return
        }

        try {
            val url  = "https://api.telegram.org/bot$botToken/sendMessage"
            val body = mapOf(
                "chat_id"    to chatId,
                "text"       to formattedMessage,
                "parse_mode" to "HTML",
            )
            rest.postForObject(url, body, Map::class.java)
            log.debug("[TELEGRAM] Notificação enviada com sucesso!")
        } catch (ex: Exception) {
            log.error("[TELEGRAM] Erro fatal ao enviar: {}", ex.message)
        }
    }
}
