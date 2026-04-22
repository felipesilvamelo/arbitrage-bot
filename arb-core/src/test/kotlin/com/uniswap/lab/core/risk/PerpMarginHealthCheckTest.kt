package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealthService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes de [PerpMarginHealthCheck] (Onda 2 — leverage 2x).
 *
 * Cobre o invariante inv.20:
 *  - Bloqueio de novas entradas quando `marginRatio < threshold`.
 *  - Permissão irrestrita de exits independente de margin ratio.
 *  - Fail-open quando snapshot ainda não foi obtido (boot).
 */
class PerpMarginHealthCheckTest {

    private val healthService = mockk<CexAccountHealthService>()
    private val threshold     = BigDecimal("0.30")
    private val check         = PerpMarginHealthCheck(healthService, threshold)

    @Test
    fun `inv20 - permite entrada quando margem acima do threshold`() {
        every { healthService.worstMarginRatio() } returns BigDecimal("0.55")
        assertThat(check.canOpenNewPosition()).isTrue()
        assertThat(check.blockReason()).isNull()
    }

    @Test
    fun `inv20 - bloqueia entrada quando margem abaixo do threshold`() {
        every { healthService.worstMarginRatio() } returns BigDecimal("0.20")
        assertThat(check.canOpenNewPosition()).isFalse()
        assertThat(check.blockReason()).contains("Margem CEX insuficiente")
    }

    @Test
    fun `inv20 - bloqueia entrada exatamente abaixo do threshold mas nao no limite`() {
        every { healthService.worstMarginRatio() } returns threshold
        // ratio == threshold deve permitir (>= no operador)
        assertThat(check.canOpenNewPosition()).isTrue()
    }

    @Test
    fun `inv20 - exits sao SEMPRE permitidos mesmo em margem critica`() {
        every { healthService.worstMarginRatio() } returns BigDecimal("0.05")
        assertThat(check.isExitAllowed()).isTrue()
    }

    @Test
    fun `inv20 - fail-open no boot quando snapshot ainda nao existe`() {
        every { healthService.worstMarginRatio() } returns null
        assertThat(check.canOpenNewPosition()).isTrue()
        assertThat(check.blockReason()).isNull()
        // Exits também permitidos no boot
        assertThat(check.isExitAllowed()).isTrue()
    }
}
