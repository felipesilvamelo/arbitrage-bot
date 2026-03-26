package com.uniswap.lab.core.onboarding

/**
 * Comando de entrada para o use case [OnboardNewPairUseCase].
 *
 * Value object imutável — representa a intenção de onboarding de um par.
 * O símbolo deve ser o ticker do token base (ex: "LINK", "UNI", "AERO").
 * O quote token é sempre USDC neste sistema.
 */
data class OnboardPairCommand(val symbol: String)
