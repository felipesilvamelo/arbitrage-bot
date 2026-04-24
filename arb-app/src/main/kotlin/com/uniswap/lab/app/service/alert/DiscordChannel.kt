package com.uniswap.lab.app.service.alert

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate

@Component
class DiscordChannel(
    @Value("\${alerts.discord.enabled:true}") override val isEnabled: Boolean,
    @Value("\${alerts.discord.webhook-url:}") private val webhookUrl: String,
) : AlertChannel {

    override val channelName: String = "Discord"
    private val log = LoggerFactory.getLogger(DiscordChannel::class.java)

    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)
        setReadTimeout(10_000)
    })

    override fun send(formattedMessage: String) {
        if (!isEnabled) return
        if (webhookUrl.isBlank()) {
            log.warn("[DISCORD] Webhook URL não encontrada. Verifique se a chave está no application.yml")
            return
        }

        val discordMarkdownMessage = translateHtmlToMarkdown(formattedMessage)

        try {
            val headers = HttpHeaders()
            headers.contentType = MediaType.APPLICATION_JSON
            val body = mapOf("content" to discordMarkdownMessage)
            val request = HttpEntity(body, headers)

            rest.postForObject(webhookUrl, request, String::class.java)
            log.debug("[DISCORD] Notificação enviada com sucesso!")
        } catch (ex: Exception) {
            log.error("[DISCORD] Erro fatal ao enviar: {}", ex.message)
        }
    }

    /**
     * Converte HTML básico (usado no AlertMessageBuilder para o Telegram)
     * para o Markdown nativo do Discord.
     */
    internal fun translateHtmlToMarkdown(html: String): String {
        return html
            // Negrito
            .replace(Regex("<b>(.*?)</b>", RegexOption.DOT_MATCHES_ALL), "**$1**")
            // Itálico
            .replace(Regex("<i>(.*?)</i>", RegexOption.DOT_MATCHES_ALL), "*$1*")
            // Code block inline
            .replace(Regex("<code>(.*?)</code>", RegexOption.DOT_MATCHES_ALL), "`$1`")
            // Pre block
            .replace(Regex("<pre>(.*?)</pre>", RegexOption.DOT_MATCHES_ALL), "```\n$1\n```")
            // Links <a href="url">texto</a> -> [texto](url)
            .replace(Regex("<a href=[\"'](.*?)[\"']>(.*?)</a>", RegexOption.DOT_MATCHES_ALL), "[$2]($1)")
    }
}
