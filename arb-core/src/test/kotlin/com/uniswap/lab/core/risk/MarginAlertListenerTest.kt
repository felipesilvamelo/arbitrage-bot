package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthUpdated
import com.uniswap.lab.core.service.AlertNotifier
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * Invariantes de [MarginAlertListener] (Onda 2 — leverage 2x).
 *
 * Cobre:
 *  - Alertas WARNING/CRITICAL disparados conforme thresholds.
 *  - Deduplicação dentro da janela de 5 min por exchange.
 *  - Escalação WARNING → CRITICAL re-emite imediatamente (muda severidade).
 *  - Recuperação (ratio acima de warning) reseta o estado para permitir novos alertas.
 *  - Alertas independentes por exchange (OKX e BINANCE não se confundem).
 */
class MarginAlertListenerTest {

    private val alertNotifier = mockk<AlertNotifier>(relaxed = true)

    /** Dedup window de 1s para facilitar teste; prod usa 5min (300_000ms). */
    private val listener = MarginAlertListener(
        alertNotifier = alertNotifier,
        warningMarginRatio  = BigDecimal("0.30"),
        criticalMarginRatio = BigDecimal("0.15"),
        dedupWindowMs       = 1_000L,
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
    fun `emite WARNING quando margem entre critical e warning`() {
        listener.onHealthUpdate(event(BigDecimal("0.25")))
        verify(exactly = 1) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }

    @Test
    fun `emite CRITICAL quando margem abaixo do critical`() {
        listener.onHealthUpdate(event(BigDecimal("0.10")))
        verify(exactly = 1) { alertNotifier.sendOperationalAlert("CRITICAL", any(), any()) }
    }

    @Test
    fun `nao emite alerta quando margem saudavel`() {
        listener.onHealthUpdate(event(BigDecimal("0.55")))
        verify(exactly = 0) { alertNotifier.sendOperationalAlert(any(), any(), any()) }
    }

    @Test
    fun `deduplica alertas dentro da janela para mesma exchange e severidade`() {
        listener.onHealthUpdate(event(BigDecimal("0.20")))
        listener.onHealthUpdate(event(BigDecimal("0.22"))) // ainda WARNING, mesmo exchange
        listener.onHealthUpdate(event(BigDecimal("0.18")))

        verify(exactly = 1) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }

    @Test
    fun `escala de WARNING para CRITICAL emite imediatamente mesmo dentro da janela`() {
        listener.onHealthUpdate(event(BigDecimal("0.20")))       // WARNING
        listener.onHealthUpdate(event(BigDecimal("0.10")))       // CRITICAL (escalação)

        verify(exactly = 1) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
        verify(exactly = 1) { alertNotifier.sendOperationalAlert("CRITICAL", any(), any()) }
    }

    @Test
    fun `recuperacao acima de warning reseta estado e permite novo alerta apos queda`() {
        listener.onHealthUpdate(event(BigDecimal("0.20"))) // WARNING
        listener.onHealthUpdate(event(BigDecimal("0.60"))) // recupera — reset
        listener.onHealthUpdate(event(BigDecimal("0.25"))) // WARNING de novo

        verify(exactly = 2) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }

    @Test
    fun `alertas independentes por exchange`() {
        listener.onHealthUpdate(event(BigDecimal("0.20"), exchange = "OKX"))
        listener.onHealthUpdate(event(BigDecimal("0.20"), exchange = "BINANCE"))

        verify(exactly = 2) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }

    @Test
    fun `re-emite apos dedup window expirar`() {
        listener.onHealthUpdate(event(BigDecimal("0.20")))
        Thread.sleep(1_100L) // dedupWindowMs = 1s
        listener.onHealthUpdate(event(BigDecimal("0.22")))

        verify(exactly = 2) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }
}
