package com.uniswap.lab.domain.onboarding

/**
 * Metadados on-chain de um token descobertos durante o onboarding de um novo par.
 *
 * Inclui informações necessárias para construir o [com.uniswap.lab.domain.models.PairConfig]:
 * endereço ERC-20, precisão decimal e parâmetros da pool Uniswap V4.
 */
data class TokenMetadata(
    /** Símbolo do token (ex: "LINK", "UNI"). */
    val symbol: String,
    /** Endereço do contrato ERC-20 na rede Base (ex: "0x88Fb..."). */
    val address: String,
    /** Casas decimais do token (ex: 18 para LINK, 8 para WBTC). */
    val decimals: Int,
    /** Fee tier da pool Uniswap V4 mais líquida (ex: 3000 = 0.3%). */
    val poolFee: Int,
    /** Espaçamento de ticks correspondente ao fee tier (ex: 60 para 0.3%). */
    val poolTickSpacing: Int,
)
