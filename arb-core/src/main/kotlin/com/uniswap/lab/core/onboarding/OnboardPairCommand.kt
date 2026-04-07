package com.uniswap.lab.core.onboarding

/**
 * Comando de entrada para o use case [OnboardNewPairUseCase].
 *
 * Value object imutável — representa a intenção de onboarding de um par.
 * O símbolo deve ser o ticker do token base (ex: "LINK", "UNI", "AERO").
 * O quote token é sempre USDC neste sistema.
 *
 * @param autoEnabled Se true, o par é persistido com [PairConfig.enabled] = true e um
 *                    [com.uniswap.lab.core.event.NewPairDiscoveredEvent] é publicado para
 *                    hot-reload do engine sem reinicialização.
 *                    Se false (padrão), o par é criado suspenso para revisão manual do operador.
 */
data class OnboardPairCommand(
    val symbol: String,
    val autoEnabled: Boolean = false,
)
