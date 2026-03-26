package com.uniswap.lab.domain.onboarding

/**
 * Port de saída para descoberta de exchanges CEX que suportam um token.
 *
 * Implementações devem consultar as APIs REST da OKX e Binance para verificar
 * se o par TOKEN/USDT ou TOKEN/USDC possui mercado ativo com liquidez suficiente.
 *
 * Retorna sempre um [CexDiscoveryResult] — nunca lança exceção.
 * Quando nenhuma exchange suporta o token, retorna resultado com lista vazia.
 */
interface CexDiscoveryPort {
    fun discoverCexCandidates(symbol: String): CexDiscoveryResult
}
