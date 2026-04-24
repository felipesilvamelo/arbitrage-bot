package com.uniswap.lab.app.service.alert

/**
 * Contrato de canal de alerta (port).
 *
 * Cada implementação representa um transporte específico (Telegram, Discord, etc.)
 * e é descoberta automaticamente pelo Spring como `List<AlertChannel>` em
 * [AlertNotificationService], que faz fan-out da mesma mensagem formatada.
 *
 * A mensagem recebida já vem pronta pelo [AlertMessageBuilder] em HTML —
 * canais que não suportam HTML (ex.: Discord) devem converter internamente.
 */
interface AlertChannel {
    /** Nome humano usado em logs de falha/diagnóstico. */
    val channelName: String

    /** Permite desabilitar o canal via configuração sem removê-lo do contexto. */
    val isEnabled: Boolean

    /** Envia a mensagem já formatada. Falhas devem ser capturadas internamente. */
    fun send(formattedMessage: String)
}
