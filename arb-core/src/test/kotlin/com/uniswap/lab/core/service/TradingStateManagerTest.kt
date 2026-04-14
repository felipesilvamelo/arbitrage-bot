package com.uniswap.lab.core.service

import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.event.MaxPositionsReachedEvent
import com.uniswap.lab.core.event.PositionSlotFreedEvent
import com.uniswap.lab.core.execution.HedgedExecutionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher

/**
 * Testes unitários do [TradingStateManager].
 *
 * Cobrem todas as transições do circuit breaker de capacidade:
 *  1. RUNNING → PAUSED  quando totalPositions >= maxAllowed
 *  2. PAUSED  → RUNNING quando totalPositions <  maxAllowed
 *  3. Estabilidade: estado não muda quando já está no target
 *  4. Shadow positions contam no total
 *  5. Eventos Spring são publicados apenas nas transições
 */
class TradingStateManagerTest {

    private val hedged    = mockk<HedgedExecutionService>(relaxed = true)
    private val publisher = mockk<ApplicationEventPublisher>(relaxed = true)
    private val exitProps = ExitEngineProperties(maxConcurrentPerpPositions = 3)

    private lateinit var manager: TradingStateManager

    @BeforeEach
    fun setup() {
        every { hedged.openPerpCount() } returns 0
        every { hedged.openShadowPerpCount() } returns 0
        manager = TradingStateManager(hedged, exitProps, publisher)
    }

    // ── Transição 1: RUNNING → PAUSED ────────────────────────────────────────

    @Test
    fun `should pause entries when real positions reach max`() {
        every { hedged.openPerpCount() } returns 3
        every { hedged.openShadowPerpCount() } returns 0

        manager.checkCapacity()

        assertThat(manager.isEntryPaused()).isTrue()
        verify(exactly = 1) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }
    }

    @Test
    fun `should pause entries when shadow positions fill remaining slots`() {
        every { hedged.openPerpCount() } returns 1
        every { hedged.openShadowPerpCount() } returns 2

        manager.checkCapacity()

        assertThat(manager.isEntryPaused()).isTrue()
        verify(exactly = 1) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }
    }

    @Test
    fun `should pause entries when total exceeds max`() {
        every { hedged.openPerpCount() } returns 4
        every { hedged.openShadowPerpCount() } returns 0

        manager.checkCapacity()

        assertThat(manager.isEntryPaused()).isTrue()
    }

    // ── Transição 2: PAUSED → RUNNING ────────────────────────────────────────

    @Test
    fun `should resume entries when positions drop below max`() {
        // Saturar primeiro
        every { hedged.openPerpCount() } returns 3
        every { hedged.openShadowPerpCount() } returns 0
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isTrue()

        // Simular ExitEngine fechando uma posição
        every { hedged.openPerpCount() } returns 2
        manager.checkCapacity()

        assertThat(manager.isEntryPaused()).isFalse()
        verify(exactly = 1) { publisher.publishEvent(ofType<PositionSlotFreedEvent>()) }
    }

    @Test
    fun `should resume entries when all positions are closed`() {
        // Saturar primeiro
        every { hedged.openPerpCount() } returns 3
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isTrue()

        // Todas zeradas
        every { hedged.openPerpCount() } returns 0
        manager.checkCapacity()

        assertThat(manager.isEntryPaused()).isFalse()
        verify(exactly = 1) { publisher.publishEvent(ofType<PositionSlotFreedEvent>()) }
    }

    // ── Estabilidade: sem transição espúria ───────────────────────────────────

    @Test
    fun `should not publish event when already paused and still saturated`() {
        every { hedged.openPerpCount() } returns 3
        manager.checkCapacity()
        verify(exactly = 1) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }

        // Segunda chamada no mesmo estado
        manager.checkCapacity()

        // NÃO deve ter publicado segundo evento
        verify(exactly = 1) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }
    }

    @Test
    fun `should not publish event when already running and below max`() {
        every { hedged.openPerpCount() } returns 1

        manager.checkCapacity()

        verify(exactly = 0) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }
        verify(exactly = 0) { publisher.publishEvent(ofType<PositionSlotFreedEvent>()) }
    }

    // ── isEntryPaused() default ──────────────────────────────────────────────

    @Test
    fun `should start with entries NOT paused`() {
        assertThat(manager.isEntryPaused()).isFalse()
    }

    // ── Ciclo completo: RUNNING → PAUSED → RUNNING → PAUSED ─────────────────

    @Test
    fun `should complete full cycle pause and resume`() {
        assertThat(manager.isEntryPaused()).isFalse()

        // RUNNING → PAUSED
        every { hedged.openPerpCount() } returns 2
        every { hedged.openShadowPerpCount() } returns 1  // total = 3 = max
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isTrue()

        // Estável
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isTrue()

        // PAUSED → RUNNING
        every { hedged.openShadowPerpCount() } returns 0  // total = 2 < max
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isFalse()

        // RUNNING → PAUSED de novo
        every { hedged.openPerpCount() } returns 3         // total = 3 = max
        manager.checkCapacity()
        assertThat(manager.isEntryPaused()).isTrue()

        // Verificação final
        verify(exactly = 2) { publisher.publishEvent(ofType<MaxPositionsReachedEvent>()) }
        verify(exactly = 1) { publisher.publishEvent(ofType<PositionSlotFreedEvent>()) }
    }

    // ── Event payload ────────────────────────────────────────────────────────

    @Test
    fun `MaxPositionsReachedEvent should contain correct counts`() {
        val eventSlot = slot<MaxPositionsReachedEvent>()

        every { hedged.openPerpCount() } returns 2
        every { hedged.openShadowPerpCount() } returns 1
        manager.checkCapacity()

        verify { publisher.publishEvent(capture(eventSlot)) }
        assertThat(eventSlot.captured.currentCount).isEqualTo(3)
        assertThat(eventSlot.captured.maxAllowed).isEqualTo(3)
    }

    @Test
    fun `PositionSlotFreedEvent should contain correct counts`() {
        // Coleta TODOS os eventos publicados para filtrar por tipo — evita capturar
        // o MaxPositionsReachedEvent anterior ao invés do PositionSlotFreedEvent.
        val publishedEvents = mutableListOf<Any>()
        every { publisher.publishEvent(capture(publishedEvents)) } returns Unit

        // Saturar primeiro
        every { hedged.openPerpCount() } returns 3
        manager.checkCapacity()

        // Liberar
        every { hedged.openPerpCount() } returns 1
        manager.checkCapacity()

        val event = publishedEvents.filterIsInstance<PositionSlotFreedEvent>().single()
        assertThat(event.currentCount).isEqualTo(1)
        assertThat(event.maxAllowed).isEqualTo(3)
    }

    // ── status() ─────────────────────────────────────────────────────────────

    @Test
    fun `status should reflect current state`() {
        every { hedged.openPerpCount() } returns 2
        every { hedged.openShadowPerpCount() } returns 1

        val status = manager.status()

        assertThat(status["entryPaused"]).isEqualTo(false)
        assertThat(status["openPerp"]).isEqualTo(2)
        assertThat(status["openShadowPerp"]).isEqualTo(1)
        assertThat(status["totalOpen"]).isEqualTo(3)
        assertThat(status["maxAllowed"]).isEqualTo(3)
    }
}
