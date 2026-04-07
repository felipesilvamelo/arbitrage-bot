package com.uniswap.lab.cex

import java.math.BigDecimal

/**
 * Representa um token descoberto via varredura de tickers de mercado CEX.
 *
 * @param symbol        Símbolo do token base (ex: "LINK", "UNI")
 * @param productId     ID do produto na exchange (ex: "LINKUSDT", "LINK-USDT")
 * @param quoteVolume24h Volume em quote (USDT) nas últimas 24h — usado para ordenação por hype
 * @param exchangeId    Exchange de origem (ex: "BINANCE", "OKX")
 */
data class CexTopToken(
    val symbol: String,
    val productId: String,
    val quoteVolume24h: BigDecimal,
    val exchangeId: String,
)

/**
 * Port de varredura de mercado: retorna os tokens com maior volume 24h de uma exchange CEX.
 *
 * Implementado por [com.uniswap.lab.cex.BinanceTradeClient] e [com.uniswap.lab.cex.OkxTradeClient].
 * Consumido pelo [com.uniswap.lab.core.discovery.MarketDiscoveryJob] para descoberta autônoma
 * de pares de arbitragem candidatos.
 *
 * Invariante: nunca lança exceção — retorna lista vazia em caso de falha.
 */
interface CexMarketScannerPort {

    /** Identificador da exchange (ex: "OKX", "BINANCE"). */
    fun exchangeId(): String

    /**
     * Retorna os top [limit] tokens por volume de quote (USDT) nas últimas 24h.
     *
     * @param instType Tipo de mercado: "SPOT" (padrão) ou "SWAP"/"FUTURES" para perpétuos.
     * @param limit    Número máximo de tokens a retornar.
     */
    fun fetchTopTokensByVolume(instType: String = "SPOT", limit: Int = 50): List<CexTopToken>
}
