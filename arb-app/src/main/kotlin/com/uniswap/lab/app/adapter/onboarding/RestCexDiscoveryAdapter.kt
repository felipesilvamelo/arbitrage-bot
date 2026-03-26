package com.uniswap.lab.app.adapter.onboarding

import com.uniswap.lab.domain.onboarding.CexDiscoveryPort
import com.uniswap.lab.domain.onboarding.CexDiscoveryResult
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

private val log = LoggerFactory.getLogger(RestCexDiscoveryAdapter::class.java)

/**
 * Adapter STUB de descoberta de mercados CEX via OKX e Binance REST APIs.
 *
 * TODO: Implementar chamadas reais:
 *  OKX   → GET /api/v5/public/instruments?instType=SPOT&instId={SYMBOL}-USDT
 *           Verificar campo "state" == "live" e "quoteCcy" in ["USDT","USDC"]
 *  Binance → GET /api/v3/exchangeInfo?symbol={SYMBOL}USDT
 *             Verificar "status" == "TRADING" e "permissions" contém "SPOT"
 *
 * Retorna lista vazia para todos os tokens enquanto a implementação real não estiver disponível.
 * Substituir por implementação real antes de habilitar o endpoint em produção.
 */
@Component
class RestCexDiscoveryAdapter : CexDiscoveryPort {

    override fun discoverCexCandidates(symbol: String): CexDiscoveryResult {
        log.info(
            "stub: cexDiscovery symbol={} would_call=https://www.okx.com/api/v5/public/instruments?instType=SPOT&instId={}-USDT",
            symbol, symbol,
        )
        log.info(
            "stub: cexDiscovery symbol={} would_call=https://api.binance.com/api/v3/exchangeInfo?symbol={}USDT",
            symbol, symbol,
        )
        // TODO: implementar descoberta real via OKX /instruments + Binance /exchangeInfo
        return CexDiscoveryResult(candidates = emptyList())
    }
}
