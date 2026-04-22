package com.uniswap.lab.cex

import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap

/**
 * Evento publicado quando o snapshot de [CexAccountHealth] é atualizado.
 *
 * Consumido por:
 *  - `ArbitrageMetrics` — exporta gauges Prometheus (Onda 2.4)
 *  - `TelegramService`  — dispara alerta crítico/warning (Onda 2.5)
 *  - `GlobalKillSwitch` — aciona kill quando margin ratio < threshold (Onda 2.3)
 *
 * Modelado como evento Spring para preservar a invariante EDA da arquitetura
 * (hot-path livre de I/O — vide CLAUDE.md §2).
 */
data class CexAccountHealthUpdated(val health: CexAccountHealth)

/**
 * Serviço de observabilidade de saúde da conta CEX (Onda 2 — leverage 2x).
 *
 * Mantém em memória o snapshot mais recente de [CexAccountHealth] por exchange,
 * atualizado periodicamente (default 30s) via [refreshAll] em background.
 *
 * Invariantes:
 *  - **Zero I/O no hot-path** — ArbEngines leem apenas o cache volátil via [latest].
 *  - **Fail-closed**: se uma exchange retornar `null` em [CexTradeClient.fetchAccountHealth],
 *    o cache anterior **não é apagado** — mantemos o último valor conhecido para evitar
 *    falsos positivos de "margem desconhecida". Apenas o timestamp envelhece.
 *  - **Spring Event** — atualizações disparam [CexAccountHealthUpdated] para consumidores
 *    desacoplados (métricas, Telegram, kill-switch).
 *
 * Quando [registry] está vazio (ex: ambiente de teste sem exchange registrada), o serviço
 * é no-op — [latest] retorna sempre `null` e o scheduler não faz chamadas de rede.
 */
@Service
class CexAccountHealthService(
    private val registry:        CexClientRegistry,
    private val eventPublisher:  ApplicationEventPublisher,
) {
    private val log = LoggerFactory.getLogger(CexAccountHealthService::class.java)

    private val cache = ConcurrentHashMap<String, CexAccountHealth>()

    /** Retorna o snapshot mais recente para [exchangeId], ou `null` se nunca foi obtido. */
    fun latest(exchangeId: String): CexAccountHealth? = cache[exchangeId.uppercase()]

    /** Retorna todos os snapshots em cache (cópia imutável). */
    fun all(): Map<String, CexAccountHealth> = cache.toMap()

    /**
     * Pior margin ratio entre todas as exchanges em cache.
     * Usado pelo [com.uniswap.lab.core.risk.PerpMarginHealthCheck] e pelo kill-switch.
     * Retorna `null` se não houver snapshot algum.
     */
    fun worstMarginRatio(): BigDecimal? =
        cache.values.minByOrNull { it.marginRatio }?.marginRatio

    /**
     * Atualiza o snapshot de saúde de **todas** as exchanges registradas.
     *
     * Cada falha é isolada (uma exchange offline não afeta as demais).
     * Publica [CexAccountHealthUpdated] para cada snapshot bem-sucedido.
     */
    fun refreshAll() {
        if (registry.enabledExchangeIds().isEmpty()) return
        for (exchangeId in registry.enabledExchangeIds()) {
            val client = registry.getClient(exchangeId) ?: continue
            try {
                val health = client.fetchAccountHealth()
                if (health != null) {
                    cache[exchangeId.uppercase()] = health
                    eventPublisher.publishEvent(CexAccountHealthUpdated(health))
                    log.debug("[CEX][HEALTH] {} equity={} marginRatio={} upl={}",
                        exchangeId, health.accountEquityUsd, health.marginRatio, health.unrealizedPnlUsd)
                }
            } catch (e: Exception) {
                log.warn("[CEX][HEALTH] Falha ao atualizar {}: {}", exchangeId, e.message)
            }
        }
    }

    /** Scheduler de 30s — frequência alta o bastante para reagir a movimentos adversos sob 2x. */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 15_000L)
    fun scheduledRefresh() {
        refreshAll()
    }
}
