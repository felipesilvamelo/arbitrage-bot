package com.uniswap.lab.core.metrics

import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe in-memory store for arbitrage P&L telemetry.
 *
 * All mutations are lock-free via atomics; readers can call from any thread.
 */
@Component
class ArbitrageMetrics {

    val totalTrades:   AtomicLong = AtomicLong(0L)
    val buySkipsUsdc:  AtomicLong = AtomicLong(0L)

    private val _totalLatencyMs:    AtomicLong                  = AtomicLong(0L)
    private val _lastRequiredUsdc:  AtomicReference<BigDecimal> = AtomicReference(BigDecimal.ZERO)

    // ── Capital delta tracking (ETH-denominated) ────────────────────────────
    // Total_ETH = ETH_físico + USDC / Preço_ETH_CEX
    // Capturado uma única vez no startup; null até o primeiro onApplicationReady.
    val initialTotalEth: AtomicReference<BigDecimal?> = AtomicReference(null)

    /** Define o patrimônio inicial em ETH. Idempotente: só grava se ainda não foi definido. */
    fun setInitialTotalEth(value: BigDecimal) {
        initialTotalEth.compareAndSet(null, value)
    }

    // ── Writes ─────────────────────────────────────────────────────────────

    fun recordTrade(latencyMs: Long) {
        totalTrades.incrementAndGet()
        _totalLatencyMs.addAndGet(latencyMs)
    }

    /** Registra um BUY ignorado por saldo USDC insuficiente. */
    fun recordUsdcSkip(required: BigDecimal) {
        buySkipsUsdc.incrementAndGet()
        _lastRequiredUsdc.set(required)
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    fun lastRequiredUsdc(): BigDecimal = _lastRequiredUsdc.get()

    fun avgLatencyMs(): Long {
        val count = totalTrades.get()
        return if (count == 0L) 0L else _totalLatencyMs.get() / count
    }
}
