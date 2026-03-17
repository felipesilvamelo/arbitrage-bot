package com.uniswap.lab.domain.models

/**
 * Configuração de uma exchange CEX candidata para um par de arbitragem.
 *
 * Todas as exchanges são candidatas iguais — sem hierarquia primária/secundária.
 * A lista [PairConfig.cexCandidates] pode conter N entradas; o [CexRouter]
 * seleciona a melhor a cada ciclo com base no book real (bid/ask).
 *
 * O único requisito operacional é que ao menos uma exchange desta lista
 * esteja globalmente habilitada em `arbitrage.exchanges.*`.
 */
data class CexExchangeConfig(
    /** Identificador da exchange (ex: "OKX", "BINANCE"). */
    val exchangeId: String,
    /** Product ID nesta exchange (ex: "ETH-USDT", "ETHUSDT"). */
    val productId: String,
)
