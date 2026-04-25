package com.uniswap.lab.app.service.alert

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestTemplate

/**
 * Canal de alerta que envia mensagens via Webhook do Discord.
 *
 * Recebe mensagens já formatadas em HTML pelo [AlertMessageBuilder]
 * (SSOT de templates, originalmente voltado ao Telegram) e as traduz
 * para o Markdown nativo suportado pelo Discord.
 */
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

    /**
     * Formato canônico de webhook do Discord. URLs de UI (`/channels/...`)
     * retornam HTTP 200 com HTML da SPA e descartam o payload silenciosamente,
     * por isso a validação acontece antes do POST e não apenas em catch de exceção.
     */
    private val webhookUrlRegex = Regex("^https://(?:discord|discordapp)\\.com/api/webhooks/\\d+/.+$")

    override fun send(formattedMessage: String) {
        if (!isEnabled) return
        if (webhookUrl.isBlank()) {
            log.warn("[DISCORD] Webhook URL não encontrada. Verifique se a chave está no application.yml")
            return
        }
        if (!webhookUrlRegex.matches(webhookUrl)) {
            log.error(
                "[DISCORD] DISCORD_WEBHOOK_URL inválida — esperado formato " +
                    "https://discord.com/api/webhooks/<ID>/<TOKEN>. Alerta não será enviado."
            )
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
     * Converte o HTML gerado pelo [AlertMessageBuilder] para Markdown nativo do Discord.
     *
     * Tags inline (`<b>`, `<i>`, `<code>`, `<a>`) usam regex sem DOT_MATCHES_ALL
     * para evitar que uma tag não-fechada colapse a mensagem inteira em bold/italic.
     * Apenas `<pre>` aceita quebras de linha.
     *
     * Entidades HTML (`&amp;`, `&lt;`, `&gt;`, `&quot;`, `&#39;`) são decodificadas
     * por último para que o texto final esteja em Unicode literal.
     */
    internal fun translateHtmlToMarkdown(html: String): String {
        return html
            .replace(Regex("<b>(.+?)</b>"), "**$1**")
            .replace(Regex("<i>(.+?)</i>"), "*$1*")
            .replace(Regex("<code>(.+?)</code>"), "`$1`")
            .replace(Regex("<pre>(.+?)</pre>", RegexOption.DOT_MATCHES_ALL), "```\n$1\n```")
            .replace(Regex("<a href=[\"'](.+?)[\"']>(.+?)</a>"), "[$2]($1)")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
    }
}
