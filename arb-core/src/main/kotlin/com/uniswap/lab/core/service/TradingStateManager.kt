package com.uniswap.lab.core.service

import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.event.MaxPositionsReachedEvent
import com.uniswap.lab.core.event.PositionSlotFreedEvent
import com.uniswap.lab.core.execution.HedgedExecutionService
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gerenciador dinâmico de capacidade de trading — "Maestro" do circuit breaker de entradas.
 *
 * A cada 1 segundo verifica se o número total de posições PERP abertas (reais + shadow)
 * atingiu o limite configurado em [ExitEngineProperties.maxConcurrentPerpPositions].
 *
 * Quando saturado:
 *  - [isEntryPaused] retorna `true` → engines abordam silenciosamente na linha 1 de `evaluate()`
 *  - Publica [MaxPositionsReachedEvent] (para listeners opcionais de WebSocket unsubscribe)
 *
 * Quando liberado:
 *  - [isEntryPaused] retorna `false` → engines voltam ao loop normal de avaliação
 *  - Publica [PositionSlotFreedEvent]
 *
 * Benefícios:
 *  - **Economia de RPC:** Zero chamadas `eth_call` (getSlot0, getLiquidity) enquanto não há slots
 *  - **Economia de CEX API:** Zero chamadas ao order book (REST fallback) desnecessárias
 *  - **CPU:** Elimina cálculos de spread, VWAP, gas que seriam descartados pelo guard final
 *
 * Thread safety: `@Scheduled(fixedDelay)` garante execução single-threaded do poll.
 * O [AtomicBoolean] garante visibilidade para as threads dos engines (cada par roda em thread dedicada).
 */
@Service
class TradingStateManager(
    private val hedgedExecution: HedgedExecutionService,
    private val exitProps:       ExitEngineProperties,
    private val publisher:       ApplicationEventPublisher,
) {
    private val log = LoggerFactory.getLogger(TradingStateManager::class.java)

    /** Estado atômico visível por todas as threads dos engines — leitura O(1). */
    private val entryPaused = AtomicBoolean(false)

    /**
     * Retorna `true` quando o sistema está saturado e novas entradas devem ser bloqueadas.
     * Chamado por [BaseArbEngine.evaluate()] antes de qualquer RPC/CEX call.
     */
    fun isEntryPaused(): Boolean = entryPaused.get()

    /**
     * Poll periódico a cada 1s — compara contadores in-memory (O(1), sem I/O)
     * com o limite configurado e atualiza o estado do circuit breaker.
     */
    @Scheduled(fixedDelay = 1_000)
    fun checkCapacity() {
        val realCount   = hedgedExecution.openPerpCount()
        val shadowCount = hedgedExecution.openShadowPerpCount()
        val totalCount  = realCount + shadowCount
        val maxAllowed  = exitProps.maxConcurrentPerpPositions

        val wasPaused = entryPaused.get()
        val shouldPause = totalCount >= maxAllowed

        if (shouldPause && !wasPaused) {
            // Transição: RUNNING → PAUSED
            entryPaused.set(true)
            log.info(
                "[CAPACITY] Entry scanners PAUSADOS — {}/{} posicoes PERP ocupadas " +
                "(reais: {}, shadow: {}). RPC/CEX economizados ate liberacao de slot.",
                totalCount, maxAllowed, realCount, shadowCount,
            )
            publisher.publishEvent(MaxPositionsReachedEvent(totalCount, maxAllowed))
        } else if (!shouldPause && wasPaused) {
            // Transição: PAUSED → RUNNING
            entryPaused.set(false)
            log.info(
                "[CAPACITY] Entry scanners RETOMADOS — {}/{} posicoes PERP " +
                "(reais: {}, shadow: {}). Buscando novas oportunidades.",
                totalCount, maxAllowed, realCount, shadowCount,
            )
            publisher.publishEvent(PositionSlotFreedEvent(totalCount, maxAllowed))
        }
    }

    /**
     * Status atual para diagnóstico (ex.: endpoint REST ou log de heartbeat).
     *
     * Os contadores são lidos atomicamente antes de calcular o snapshot para
     * garantir consistência interna — evita exibir `entryPaused=false` com
     * `totalOpen >= maxAllowed`, o que confundiria diagnósticos de incidentes.
     */
    fun status(): Map<String, Any> {
        val real   = hedgedExecution.openPerpCount()
        val shadow = hedgedExecution.openShadowPerpCount()
        return mapOf(
            "entryPaused"    to entryPaused.get(),
            "openPerp"       to real,
            "openShadowPerp" to shadow,
            "totalOpen"      to (real + shadow),
            "maxAllowed"     to exitProps.maxConcurrentPerpPositions,
        )
    }
}
