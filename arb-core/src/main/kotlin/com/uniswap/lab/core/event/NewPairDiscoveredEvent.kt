package com.uniswap.lab.core.event

import com.uniswap.lab.domain.models.PairConfig

/**
 * Evento Spring publicado após auto-onboarding bem-sucedido de um novo par de arbitragem.
 *
 * Consumido por [com.uniswap.lab.app.config.PairEngineConfig] via @EventListener para
 * realizar hot-reload do engine e WebSockets sem reiniciar os pares já ativos.
 *
 * Publicado por [com.uniswap.lab.core.onboarding.OnboardNewPairUseCase] quando
 * [com.uniswap.lab.core.onboarding.OnboardPairCommand.autoEnabled] = true.
 */
data class NewPairDiscoveredEvent(
    val pair: PairConfig,
    /** Identificador da origem do evento (ex: "MarketDiscoveryJob", "Admin"). */
    val source: String = "MarketDiscoveryJob",
)
