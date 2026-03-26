package com.uniswap.lab.core.service

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kill-switch dinâmico para os modos de negociação SPOT e PERP.
 *
 * Thread-safe via [AtomicBoolean] — leitura O(1) sem I/O no hot-path.
 * Pode ser alterado em runtime via [TradingModeAdminController] sem
 * reinicialização da aplicação.
 *
 * Comportamento por padrão: ambos os modos habilitados.
 */
@Service
class TradingModeToggleService {
    private val log = LoggerFactory.getLogger(TradingModeToggleService::class.java)

    private val _isSpotEnabled      = AtomicBoolean(true)
    private val _isPerpEnabled      = AtomicBoolean(true)
    /**
     * Flag mestre de execução real. Default false (Shadow Mode ativo por segurança).
     * Quando false, o motor avalia oportunidades mas NÃO despacha ordens para CEX/DEX.
     * Altere via POST /api/admin/trading-mode/execution?enabled=true.
     */
    private val _isExecutionEnabled = AtomicBoolean(false)

    val isSpotEnabled:      Boolean get() = _isSpotEnabled.get()
    val isPerpEnabled:      Boolean get() = _isPerpEnabled.get()
    val isExecutionEnabled: Boolean get() = _isExecutionEnabled.get()

    fun setSpotEnabled(enabled: Boolean) {
        val prev = _isSpotEnabled.getAndSet(enabled)
        if (prev != enabled)
            log.warn("[TOGGLE] SPOT: {} → {}", label(prev), label(enabled))
    }

    fun setPerpEnabled(enabled: Boolean) {
        val prev = _isPerpEnabled.getAndSet(enabled)
        if (prev != enabled)
            log.warn("[TOGGLE] PERP: {} → {}", label(prev), label(enabled))
    }

    fun setExecutionEnabled(enabled: Boolean) {
        val prev = _isExecutionEnabled.getAndSet(enabled)
        if (prev != enabled)
            log.warn("[TOGGLE] EXECUTION: {} → {}", label(prev), label(enabled))
    }

    fun status(): Map<String, Boolean> = mapOf(
        "spotEnabled"      to isSpotEnabled,
        "perpEnabled"      to isPerpEnabled,
        "executionEnabled" to isExecutionEnabled,
    )

    private fun label(v: Boolean) = if (v) "ATIVO" else "INATIVO"
}
