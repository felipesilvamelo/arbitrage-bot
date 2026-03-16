package com.uniswap.lab.core.metrics

import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import org.springframework.context.event.EventListener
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

    val totalTrades:    AtomicLong = AtomicLong(0L)
    val buySkipsUsdc:   AtomicLong = AtomicLong(0L)
    val hedgeSuccesses: AtomicLong = AtomicLong(0L)
    val hedgeFailures:  AtomicLong = AtomicLong(0L)

    private val _totalLatencyMs:    AtomicLong                  = AtomicLong(0L)
    private val _lastRequiredUsdc:  AtomicReference<BigDecimal> = AtomicReference(BigDecimal.ZERO)
    private val _totalNetProfitUsd: AtomicReference<BigDecimal> = AtomicReference(BigDecimal.ZERO)
    private val _lastNetProfitUsd:  AtomicReference<BigDecimal> = AtomicReference(BigDecimal.ZERO)

    // ── Capital delta tracking ───────────────────────────────────────────────
    // Saldos brutos no startup — armazenados separados para que o delta possa
    // ser recalculado com o MESMO preço atual, eliminando o artefato de variação
    // de preço do ETH entre o startup e o momento da leitura.
    //
    // Bug corrigido: comparar (E₀ + U₀/P₀) vs (E₁ + U₁/P₁) introduz ruído de
    // preço. O correto é (E₀ + U₀/P₁) vs (E₁ + U₁/P₁) — mesmo P₁ nos dois lados.
    val initialEthBalance:  AtomicReference<BigDecimal?> = AtomicReference(null)
    val initialUsdcBalance: AtomicReference<BigDecimal?> = AtomicReference(null)

    // Mantido apenas para exibição de referência no dashboard (snapshot no startup).
    val initialTotalEth: AtomicReference<BigDecimal?> = AtomicReference(null)

    // ── Saldos iniciais CEX — para patrimônio consolidado DEX+CEX ───────────
    val initialCexEthBalance:  AtomicReference<BigDecimal?> = AtomicReference(null)
    val initialCexUsdcBalance: AtomicReference<BigDecimal?> = AtomicReference(null)

    /**
     * Grava os saldos brutos iniciais DEX. Idempotente: só grava na primeira chamada.
     * [totalEthRef] é o snapshot ETH-equivalente no preço de startup (só para exibição).
     */
    fun setInitialBalances(eth: BigDecimal, usdc: BigDecimal, totalEthRef: BigDecimal) {
        if (initialEthBalance.compareAndSet(null, eth)) {
            initialUsdcBalance.set(usdc)
            initialTotalEth.set(totalEthRef)
        }
    }

    /**
     * Grava os saldos brutos iniciais CEX. Idempotente: só grava na primeira chamada.
     * Usado pelo dashboard para calcular o patrimônio consolidado (DEX + CEX).
     */
    fun setInitialCexBalances(eth: BigDecimal, usdc: BigDecimal) {
        if (initialCexEthBalance.compareAndSet(null, eth)) {
            initialCexUsdcBalance.set(usdc)
        }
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

    /**
     * Registra o resultado de um trade hedgeado (dual-leg DEX + CEX).
     * Thread-safe: usa CAS loop para acumulação atômica do lucro total.
     */
    fun recordHedgeTrade(netProfitUsd: BigDecimal, success: Boolean) {
        if (success) {
            hedgeSuccesses.incrementAndGet()
            var current: BigDecimal
            var next: BigDecimal
            do {
                current = _totalNetProfitUsd.get()
                next    = current.add(netProfitUsd)
            } while (!_totalNetProfitUsd.compareAndSet(current, next))
            _lastNetProfitUsd.set(netProfitUsd)
        } else {
            hedgeFailures.incrementAndGet()
        }
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    fun lastRequiredUsdc(): BigDecimal  = _lastRequiredUsdc.get()
    fun totalNetProfitUsd(): BigDecimal = _totalNetProfitUsd.get()
    fun lastNetProfitUsd(): BigDecimal  = _lastNetProfitUsd.get()

    fun avgLatencyMs(): Long {
        val count = totalTrades.get()
        return if (count == 0L) 0L else _totalLatencyMs.get() / count
    }

    /** Registra o resultado de cada ciclo de hedge publicado pelo [HedgedExecutionService]. */
    @EventListener
    fun onTradeResult(event: TradeResultEvent) {
        recordHedgeTrade(event.netProfitUsd, event.status == TradeStatus.SUCCESS)
    }
}
