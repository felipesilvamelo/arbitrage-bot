package com.uniswap.lab.app.adapter.onboarding

import com.uniswap.lab.domain.onboarding.TokenMetadata
import com.uniswap.lab.domain.onboarding.TokenMetadataPort
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

private val log = LoggerFactory.getLogger(CoinGeckoTokenMetadataAdapter::class.java)

/**
 * Adapter STUB de descoberta de metadados de tokens via CoinGecko + Uniswap V4 StateView.
 *
 * TODO: Implementar chamadas reais:
 *  1. CoinGecko /coins/list → mapear símbolo para coin ID
 *  2. CoinGecko /coins/{id}/platforms → endereço na rede Base (chain ID 8453)
 *  3. ERC-20.decimals() via eth_call → decimais on-chain
 *  4. Uniswap V4 StateView.getSlot0(poolId) → tickSpacing + fee tier da pool mais líquida
 *
 * Retorna null para todos os tokens enquanto a implementação real não estiver disponível.
 * Substituir por implementação real antes de habilitar o endpoint em produção.
 */
@Component
class CoinGeckoTokenMetadataAdapter : TokenMetadataPort {

    override fun fetchTokenMetadata(symbol: String): TokenMetadata? {
        log.info(
            "stub: tokenMetadata symbol={} would_call=https://api.coingecko.com/api/v3/coins/list?include_platform=true",
            symbol,
        )
        log.info(
            "stub: tokenMetadata symbol={} would_call=https://api.coingecko.com/api/v3/coins/{{id}}?localization=false",
            symbol,
        )
        log.info(
            "stub: tokenMetadata symbol={} would_call=StateView.getSlot0(poolId) eth_call Base chainId=8453",
            symbol,
        )
        // TODO: implementar descoberta real via CoinGecko API + Uniswap V4 StateView on-chain
        return null
    }
}
