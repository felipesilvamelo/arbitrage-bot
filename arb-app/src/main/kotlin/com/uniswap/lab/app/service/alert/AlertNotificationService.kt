package com.uniswap.lab.app.service.alert

import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import com.uniswap.lab.core.service.AlertNotifier
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Serviço central de notificações — implementa o contrato [AlertNotifier] do
 * `arb-core` e faz fan-out assíncrono para todos os [AlertChannel] habilitados.
 *
 * Isola falha de canal: uma exceção em um transporte não impede os demais.
 * Escuta [TradeResultEvent] para disparar alertas operacionais (split-fill,
 * self-arb, CEX esgotada) sem acoplamento ao hot-path de execução.
 */
@Service
class AlertNotificationService(
    private val builder: AlertMessageBuilder,
    private val channels: List<AlertChannel>,
) : AlertNotifier {

    private val log = LoggerFactory.getLogger(AlertNotificationService::class.java)

    @Async
    override fun sendTradeNotification(
        side:     String,
        amount:   BigDecimal,
        deltaUsd: BigDecimal,
        totalUsd: BigDecimal,
        txHash:   String,
        gainPct:  BigDecimal?,
        dexUsd:   BigDecimal,
        cexUsd:   BigDecimal,
    ) {
        val activeChannels = channels.filter { it.isEnabled }
        if (activeChannels.isEmpty()) {
            log.debug("[ALERTS] Nenhum canal de alerta ativado.")
            return
        }

        val message = builder.buildTradeMessage(side, amount, deltaUsd, totalUsd, txHash, gainPct, dexUsd, cexUsd)
        
        activeChannels.forEach { channel ->
            try {
                channel.send(message)
            } catch (e: Exception) {
                log.error("[ALERTS] Falha ao enviar para o canal {}: {}", channel.channelName, e.message)
            }
        }
    }

    @Async
    override fun sendOperationalAlert(severity: String, title: String, body: String) {
        val activeChannels = channels.filter { it.isEnabled }
        if (activeChannels.isEmpty()) return

        val message = builder.buildOperationalMessage(severity, title, body)
        
        activeChannels.forEach { channel ->
            try {
                channel.send(message)
            } catch (e: Exception) {
                log.error("[ALERTS] Falha ao enviar para o canal {}: {}", channel.channelName, e.message)
            }
        }
    }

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
}
