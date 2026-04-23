package com.uniswap.lab.cex

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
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
 *  - **Tolerância a falhas transitórias**: se uma exchange retornar `null` em
 *    [CexTradeClient.fetchAccountHealth], o cache anterior **não é apagado**.
 *    Consumidores devem avaliar staleness via `timestamp` — o
 *    [com.uniswap.lab.core.risk.PerpMarginHealthCheck] fail-closes quando o
 *    snapshot envelhece além do threshold.
 *  - **Spring Event** — atualizações disparam [CexAccountHealthUpdated] para consumidores
 *    desacoplados (métricas, Telegram, kill-switch).
 *
 * Quando [registry] está vazio (ex: ambiente de teste sem exchange registrada), o serviço
 * é no-op — [latest] retorna sempre `null` e o scheduler não faz chamadas de rede.
 *
 * Nota de injeção:
 *  - O acesso a [CexClientRegistry] é feito via [ObjectProvider] para quebrar o ciclo
 *    de dependência circular — o registry é declarado como `@Bean` dentro de
 *    `PairEngineConfig`, que por sua vez depende (transitivamente) deste serviço
 *    através do `PerpMarginHealthCheck`. Mesmo padrão já usado em [CexFeeProvider].
 */
@Service
class CexAccountHealthService(
    private val registryProvider: ObjectProvider<CexClientRegistry>,
    private val eventPublisher:   ApplicationEventPublisher,
) {
    private val log = LoggerFactory.getLogger(CexAccountHealthService::class.java)

    private val registry get() = registryProvider.getObject()

    private val cache = ConcurrentHashMap<String, CexAccountHealth>()

    /** Retorna o snapshot mais recente para [exchangeId], ou `null` se nunca foi obtido. */
    fun latest(exchangeId: String): CexAccountHealth? = cache[exchangeId.uppercase()]

    /** Retorna todos os snapshots em cache (cópia imutável). */
    fun all(): Map<String, CexAccountHealth> = cache.toMap()

    /**
     * Snapshot com o pior (menor) margin ratio entre todas as exchanges em cache.
     *
     * Expõe o snapshot completo — não apenas o ratio — para que consumidores
     * possam avaliar staleness via [CexAccountHealth.timestamp] antes de confiar
     * no valor. Retorna `null` se nenhum snapshot foi obtido ainda.
     */
    fun worstHealth(): CexAccountHealth? =
        cache.values.minByOrNull { it.marginRatio }

    /**
     * Pior margin ratio entre todas as exchanges em cache (atalho sem staleness check).
     *
     * **Preferir** [worstHealth] em consumidores que precisam validar frescor do dado.
     * Retorna `null` se não houver snapshot algum.
     */
    fun worstMarginRatio(): BigDecimal? = worstHealth()?.marginRatio

    /**
     * Atualiza o snapshot de saúde de **todas** as exchanges registradas.
     *
     * Cada falha é isolada (uma exchange offline não afeta as demais).
     * Publica [CexAccountHealthUpdated] para cada snapshot bem-sucedido.
     */
    fun refreshAll() {
        val exchangeIds = registry.enabledExchangeIds()
        if (exchangeIds.isEmpty()) return
        for (exchangeId in exchangeIds) {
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

    /**
     * Scheduler de 30s com `initialDelay=0` — dispara a primeira coleta imediatamente
     * após a inicialização do bean. Combinado com o staleness gate do
     * [com.uniswap.lab.core.risk.PerpMarginHealthCheck], reduz a janela pós-boot
     * em que o bot operaria 2x sem visibilidade de margem.
     */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 0L)
    fun scheduledRefresh() {
        refreshAll()
    }
}
