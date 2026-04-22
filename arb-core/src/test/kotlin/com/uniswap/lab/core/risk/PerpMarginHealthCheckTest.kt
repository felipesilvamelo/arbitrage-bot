package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * Invariantes de [PerpMarginHealthCheck] (Onda 2 — leverage 2x).
 *
 * Cobre:
 *  - inv.20 — bloqueio/permissão de entradas baseada em `marginRatio`; exits sempre permitidos.
 *  - inv.21 — snapshot stale (além de `maxSnapshotAgeMs`) bloqueia entradas (fail-closed).
 *  - inv.21 — grace period pós-boot permite entradas enquanto aguarda primeiro snapshot;
 *             após o grace, sem snapshot → bloqueio.
 */
class PerpMarginHealthCheckTest {

    private val healthService    = mockk<CexAccountHealthService>()
    private val threshold        = BigDecimal("0.30")
    private val maxSnapshotAgeMs = 150_000L
    private val startupGraceMs   = 60_000L

    /** Clock virtual — tempo controlado por testes (inicializa em `t0`). */
    private var simulatedNowMs = 1_000_000L
    private val nowProvider: () -> Long = { simulatedNowMs }

    private val check = PerpMarginHealthCheck(
        healthService        = healthService,
        minFreeMarginRatio   = threshold,
        maxSnapshotAgeMs     = maxSnapshotAgeMs,
        startupGraceMs       = startupGraceMs,
        nowMs                = nowProvider,
    )

    private fun health(
        ratio: BigDecimal,
        ageMs: Long = 0L,
        exchange: String = "OKX",
    ) = CexAccountHealth(
        exchangeId           = exchange,
        accountEquityUsd     = BigDecimal("10000"),
        maintenanceMarginUsd = BigDecimal("100"),
        marginRatio          = ratio,
        unrealizedPnlUsd     = BigDecimal.ZERO,
        timestamp            = Instant.ofEpochMilli(simulatedNowMs - ageMs),
    )

    @Test
    fun `inv20 - permite entrada quando margem acima do threshold`() {
        every { healthService.worstHealth() } returns health(BigDecimal("0.55"))
        assertThat(check.canOpenNewPosition()).isTrue()
        assertThat(check.blockReason()).isNull()
    }

    @Test
    fun `inv20 - bloqueia entrada quando margem abaixo do threshold`() {
        every { healthService.worstHealth() } returns health(BigDecimal("0.20"))
        assertThat(check.canOpenNewPosition()).isFalse()
        assertThat(check.blockReason()).contains("Margem CEX insuficiente")
    }

    @Test
    fun `inv20 - permite entrada no limite exato do threshold`() {
        every { healthService.worstHealth() } returns health(threshold)
        assertThat(check.canOpenNewPosition()).isTrue()
    }

    @Test
    fun `inv20 - exits sao SEMPRE permitidos mesmo em margem critica`() {
        every { healthService.worstHealth() } returns health(BigDecimal("0.05"))
        assertThat(check.isExitAllowed()).isTrue()
    }

    @Test
    fun `inv20 - exits permitidos mesmo com snapshot stale`() {
        every { healthService.worstHealth() } returns health(BigDecimal("0.50"), ageMs = 10 * maxSnapshotAgeMs)
        assertThat(check.isExitAllowed()).isTrue()
    }

    @Test
    fun `inv21 - permite entrada durante grace period quando snapshot ainda nao existe`() {
        every { healthService.worstHealth() } returns null
        // Ainda dentro do grace (bootTime == simulatedNowMs na construção do check)
        simulatedNowMs += startupGraceMs / 2
        assertThat(check.canOpenNewPosition()).isTrue()
        assertThat(check.blockReason()).isNull()
    }

    @Test
    fun `inv21 - bloqueia entrada apos grace expirado sem snapshot`() {
        every { healthService.worstHealth() } returns null
        simulatedNowMs += startupGraceMs + 1_000L
        assertThat(check.canOpenNewPosition()).isFalse()
        assertThat(check.blockReason()).contains("Sem snapshot")
    }

    @Test
    fun `inv21 - bloqueia entrada quando snapshot envelhecido alem do threshold`() {
        // marginRatio saudável (0.55) MAS timestamp 200s atrás → stale (> 150s).
        every { healthService.worstHealth() } returns health(
            ratio = BigDecimal("0.55"),
            ageMs = maxSnapshotAgeMs + 50_000L,
        )
        assertThat(check.canOpenNewPosition()).isFalse()
        assertThat(check.blockReason()).contains("stale")
    }

    @Test
    fun `inv21 - aceita snapshot no limite exato do maxSnapshotAgeMs`() {
        every { healthService.worstHealth() } returns health(
            ratio = BigDecimal("0.55"),
            ageMs = maxSnapshotAgeMs, // exatamente no limite, ainda válido
        )
        assertThat(check.canOpenNewPosition()).isTrue()
    }
}
