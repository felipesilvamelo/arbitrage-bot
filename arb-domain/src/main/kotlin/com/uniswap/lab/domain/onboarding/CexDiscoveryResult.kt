package com.uniswap.lab.domain.onboarding

import com.uniswap.lab.domain.models.CexExchangeConfig

/**
 * Resultado da descoberta de exchanges CEX que suportam um token.
 *
 * [candidates] é a lista de exchanges onde o token possui mercado ativo.
 * Lista vazia indica que nenhuma exchange suporta o par — situação que deve
 * ser tratada como DomainException pelo use case chamador.
 */
data class CexDiscoveryResult(
    val candidates: List<CexExchangeConfig>,
)
