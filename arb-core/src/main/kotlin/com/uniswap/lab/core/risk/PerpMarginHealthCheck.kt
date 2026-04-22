package com.uniswap.lab.core.risk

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
 * Fonte de verdade: [CexAccountHealthService.worstMarginRatio] (pior margem entre exchanges).
 *
 * Comportamento fail-open na inicialização: enquanto `worstMarginRatio == null` (snapshot
 * ainda não obtido), permite entradas. Isso evita bloqueio total no startup antes do
 * scheduler rodar pela primeira vez. O alinhamento com o resto da estratégia (fail-closed
 * em runtime) é garantido pelo `CexInventoryService`/`PerpMarginService` que continuam
 * validando saldo USDT real.
 */
@Service
class PerpMarginHealthCheck(
    private val healthService: CexAccountHealthService,
    @Value("\${arbitrage.risk.min_free_margin_ratio:0.30}")
    private val minFreeMarginRatio: BigDecimal = BigDecimal("0.30"),
) {
    private val log = LoggerFactory.getLogger(PerpMarginHealthCheck::class.java)

    /**
     * Verifica se o bot pode abrir uma nova posição PERP.
     *
     * @return `false` apenas se a margem livre conhecida estiver abaixo de [minFreeMarginRatio].
     *         `true` se nenhum snapshot existe ainda (fail-open no boot).
     */
    fun canOpenNewPosition(): Boolean {
        val worst = healthService.worstMarginRatio() ?: return true
        val ok = worst >= minFreeMarginRatio
        if (!ok) {
            log.warn("[MARGIN-HEALTH] Bloqueando nova entrada — marginRatio={} < threshold={}",
                worst, minFreeMarginRatio)
        }
        return ok
    }

    /**
     * Exits são sempre permitidos — bloquear exit em margem baixa pioraria a situação
     * por manter delta neutro quebrado por mais tempo.
     */
    fun isExitAllowed(): Boolean = true

    /** Razão textual do bloqueio (para SKIP logs do engine). null se não bloqueado. */
    fun blockReason(): String? {
        val worst = healthService.worstMarginRatio() ?: return null
        return if (worst < minFreeMarginRatio)
            "Margem CEX insuficiente: ratio=${worst} < threshold=${minFreeMarginRatio}"
        else null
    }
}
