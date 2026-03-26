package com.uniswap.lab.domain.onboarding

/**
 * Port de saída para descoberta de metadados de tokens.
 *
 * Implementações devem buscar:
 *  1. Endereço e decimais via CoinGecko ou registro on-chain.
 *  2. Parâmetros da pool Uniswap V4 (fee, tickSpacing) via StateView on-chain.
 *
 * Retorna null quando o token não é encontrado ou não possui liquidez mínima
 * para arbitragem segura — situação que deve ser tratada como DomainException
 * pelo use case chamador.
 */
interface TokenMetadataPort {
    fun fetchTokenMetadata(symbol: String): TokenMetadata?
}
