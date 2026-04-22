package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthUpdated
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * Invariantes de [MarginCriticalKillSwitchListener] (Onda 2 — leverage 2x).
 *
 * Cobre:
 *  - `trip()` é acionado quando `marginRatio < critical_margin_ratio`.
 *  - Eventos subsequentes após kill-switch já acionado NÃO re-disparam `trip()`
 *    (evita log.error spam a cada 30s de snapshot).
 *  - Eventos com margem acima do threshold são no-op.
 */
class MarginCriticalKillSwitchListenerTest {

    private val killSwitch = mockk<GlobalKillSwitch>(relaxed = true)
    private val listener = MarginCriticalKillSwitchListener(
        killSwitch          = killSwitch,
        criticalMarginRatio = BigDecimal("0.15"),
    )

    private fun event(ratio: BigDecimal, exchange: String = "OKX") =
        CexAccountHealthUpdated(
            CexAccountHealth(
                exchangeId           = exchange,
                accountEquityUsd     = BigDecimal("1000"),
                maintenanceMarginUsd = BigDecimal("800"),
                marginRatio          = ratio,
                unrealizedPnlUsd     = BigDecimal.ZERO,
                timestamp            = Instant.now(),
            )
        )

    @Test
    fun `aciona trip quando marginRatio abaixo do critical`() {
        every { killSwitch.isKillSwitchTriggered() } returns false
        listener.onHealthUpdate(event(BigDecimal("0.10")))
        verify(exactly = 1) { killSwitch.trip(any()) }
    }

    @Test
    fun `nao aciona trip quando marginRatio exatamente no critical`() {
        every { killSwitch.isKillSwitchTriggered() } returns false
        listener.onHealthUpdate(event(BigDecimal("0.15"))) // == threshold, strict <
        verify(exactly = 0) { killSwitch.trip(any()) }
    }

    @Test
    fun `nao aciona trip quando margem saudavel`() {
        every { killSwitch.isKillSwitchTriggered() } returns false
        listener.onHealthUpdate(event(BigDecimal("0.50")))
        verify(exactly = 0) { killSwitch.trip(any()) }
    }

    @Test
    fun `eventos subsequentes nao re-disparam trip apos kill-switch acionado`() {
        // Primeiro evento: kill-switch ainda não acionado, trip é chamado.
        every { killSwitch.isKillSwitchTriggered() } returns false
        listener.onHealthUpdate(event(BigDecimal("0.10")))
        verify(exactly = 1) { killSwitch.trip(any()) }

        // Subsequentes: isKillSwitchTriggered já retorna true → short-circuit.
        every { killSwitch.isKillSwitchTriggered() } returns true
        listener.onHealthUpdate(event(BigDecimal("0.08")))
        listener.onHealthUpdate(event(BigDecimal("0.05")))
        listener.onHealthUpdate(event(BigDecimal("0.03")))

        // trip() continua sendo chamado apenas 1x total.
        verify(exactly = 1) { killSwitch.trip(any()) }
    }
}
