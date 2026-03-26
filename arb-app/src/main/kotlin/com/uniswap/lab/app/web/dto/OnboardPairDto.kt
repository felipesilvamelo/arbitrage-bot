package com.uniswap.lab.app.web.dto

/**
 * DTO de entrada para o endpoint POST /api/admin/pairs/onboard.
 *
 * Aceita o símbolo do token base a ser integrado (ex: "LINK", "UNI", "AERO").
 * O quote token é sempre USDC — implícito na arquitetura delta-neutra.
 */
data class OnboardPairRequest(val symbol: String)

/**
 * DTO de resposta do onboarding de par.
 *
 * Descreve o par criado e alerta o administrador de que a ativação é manual.
 */
data class OnboardPairResponse(
    /** Identificador do par persistido (ex: "LINK/USDC"). */
    val pairId: String,
    /** Símbolo do token base descoberto. */
    val baseToken: String,
    /** Fee tier da pool Uniswap V4 selecionada (ex: 3000 = 0.3%). */
    val poolFee: Int,
    /** Exchanges CEX onde o par foi encontrado. */
    val cexExchanges: List<String>,
    /** Produto de trading primário na CEX (ex: "LINK-USDT"). */
    val primaryCexProductId: String,
    /** Sempre false — o administrador habilita manualmente após revisão. */
    val enabled: Boolean,
    /** Mensagem informativa para o operador. */
    val message: String,
)

/**
 * DTO de erro para violações de domínio (HTTP 422).
 */
data class DomainErrorResponse(val error: String)
