package com.uniswap.lab.core.service

import com.configcat.ConfigCatClient
import org.springframework.stereotype.Service

/**
 * Kill-switch dinâmico lido do ConfigCat em tempo real.
 *
 * Avaliação das flags é O(1) na RAM local (AutoPoll mantém cache atualizado
 * em background) — zero I/O no hot-path.
 *
 * Todas as flags têm default `false`: se a CDN do ConfigCat estiver
 * inacessível ou a chave for inválida, o bot entra em Shadow Mode
 * automaticamente (fail-safe).
 *
 * Flags configuradas no dashboard ConfigCat:
 *   - execution_enabled  → habilita despache real de ordens
 *   - spot_enabled        → habilita perna SPOT
 *   - perp_enabled        → habilita perna PERP
 */
@Service
class TradingModeToggleService(private val configCatClient: ConfigCatClient) {

    val isExecutionEnabled: Boolean
        get() = configCatClient.getValue(Boolean::class.java, "execution_enabled", null, false)

    val isSpotEnabled: Boolean
        get() = configCatClient.getValue(Boolean::class.java, "spot_enabled", null, false)

    val isPerpEnabled: Boolean
        get() = configCatClient.getValue(Boolean::class.java, "perp_enabled", null, false)

    fun status(): Map<String, Boolean> = mapOf(
        "executionEnabled" to isExecutionEnabled,
        "spotEnabled"      to isSpotEnabled,
        "perpEnabled"      to isPerpEnabled,
    )
}
