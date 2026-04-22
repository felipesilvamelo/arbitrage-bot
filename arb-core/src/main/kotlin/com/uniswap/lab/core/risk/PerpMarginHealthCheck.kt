package com.uniswap.lab.core.risk

import com.uniswap.lab.cex.CexAccountHealth
import com.uniswap.lab.cex.CexAccountHealthService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal

/**
 * Trava de risco que bloqueia novas entradas PERP quando a margem livre da CEX
 * cai abaixo de threshold seguro (Onda 2 — leverage 2x).
 *
 * Invariante (inv.20):
 *  - Quando `marginRatio < minFreeMarginRatio` (default 0.30 = 30% livre),
 *    [canOpenNewPosition] retorna `false` e o ArbEngine pula a entrada com SKIP.
 *  - **Exits são SEMPRE permitidos** — [isExitAllowed] retorna `true` incondicionalmente.
 *    Bloquear exit em margem baixa pioraria a situação (delta-neutro quebrado).
 *
 * Fonte de verdade: [CexAccountHealthService.worstHealth] (pior snapshot entre exchanges).
 *
 * Política anti-stale (inv.21):
 *  - **Grace period pós-boot** (`startupGraceMs`, default 60s): enquanto nenhum snapshot
 *    existir e o bot tiver iniciado há menos que esse intervalo, [canOpenNewPosition]
 *    retorna `true`. Permite o scheduler dar sua primeira passada.
 *  - **Staleness gate** (`maxSnapshotAgeMs`, default 150s = 5× refresh): snapshots mais
 *    antigos são tratados como `null` e bloqueiam entradas. Evita operar com dado
 *    congelado quando a API da exchange fica offline prolongadamente.
 *  - **Fail-closed após grace**: passado `startupGraceMs` sem nenhum snapshot,
 *    bloqueia entradas — o bot não deve operar 2x às cegas.
 */
@Service
class PerpMarginHealthCheck(
    private val healthService: CexAccountHealthService,
    @Value("\${arbitrage.risk.min_free_margin_ratio:0.30}")
    private val minFreeMarginRatio: BigDecimal = BigDecimal("0.30"),
    @Value("\${arbitrage.risk.max_snapshot_age_ms:150000}")
    private val maxSnapshotAgeMs: Long = 150_000L,
    @Value("\${arbitrage.risk.startup_grace_ms:60000}")
    private val startupGraceMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val log = LoggerFactory.getLogger(PerpMarginHealthCheck::class.java)

    private val bootTimeMs: Long = nowMs()

    /**
     * Verifica se o bot pode abrir uma nova posição PERP.
     *
     * @return `false` se: (a) snapshot atual abaixo do threshold, (b) snapshot envelhecido
     *         além de [maxSnapshotAgeMs], ou (c) nenhum snapshot após [startupGraceMs].
     *         `true` durante o grace period inicial (boot) ou quando ratio ≥ threshold.
     */
    fun canOpenNewPosition(): Boolean {
        val reason = evaluateBlock() ?: return true
        log.warn("[MARGIN-HEALTH] Bloqueando nova entrada — {}", reason)
        return false
    }

    /**
     * Exits são sempre permitidos — bloquear exit em margem baixa pioraria a situação
     * por manter delta neutro quebrado por mais tempo.
     */
    fun isExitAllowed(): Boolean = true

    /** Razão textual do bloqueio (para SKIP logs do engine). null se não bloqueado. */
    fun blockReason(): String? = evaluateBlock()

    /** Núcleo de decisão — compartilhado entre [canOpenNewPosition] e [blockReason]. */
    private fun evaluateBlock(): String? {
        val health = healthService.worstHealth()
        val now = nowMs()

        if (health == null) {
            val bootAgeMs = now - bootTimeMs
            return if (bootAgeMs <= startupGraceMs) {
                null // grace period — ainda aguardando primeiro snapshot
            } else {
                "Sem snapshot de saúde CEX após ${bootAgeMs}ms de boot " +
                    "(grace=${startupGraceMs}ms esgotado)"
            }
        }

        val ageMs = now - health.timestamp.toEpochMilli()
        if (ageMs > maxSnapshotAgeMs) {
            return "Snapshot ${health.exchangeId} stale: age=${ageMs}ms > " +
                "max=${maxSnapshotAgeMs}ms (threshold de frescor)"
        }

        return if (health.marginRatio < minFreeMarginRatio) {
            "Margem CEX insuficiente em ${health.exchangeId}: " +
                "ratio=${health.marginRatio} < threshold=${minFreeMarginRatio}"
        } else null
    }

    /** Exposto para métricas/diagnóstico — snapshot corrente usado nos checks. */
    fun currentHealth(): CexAccountHealth? = healthService.worstHealth()
}
