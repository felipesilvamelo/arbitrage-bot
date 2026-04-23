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
    /** Product ID nesta exchange (ex: "ETH-USDT", "ETHUSDT", "LINK-USDT-SWAP"). */
    val productId: String,
    /**
     * Modelo de execução: [CexTradeType.SPOT] (default) ou [CexTradeType.PERP].
     * PERP usa contratos perpétuos — hedge com apenas USDT como margem (1x cross leverage).
     */
    val tradeType: CexTradeType = CexTradeType.SPOT,
    /**
     * Funding rate adverso máximo tolerado por período de 8h (valor absoluto).
     * 0.001 = 0.10% — se |fundingRate| > este valor E a direção for adversa,
     * o [com.uniswap.lab.engine.ArbEngine] rejeita o trade PERP.
     *
     * "Adverso" depende da direção:
     *   DEX_SELL (LONG na CEX) → adverso quando fundingRate > 0
     *   DEX_BUY  (SHORT na CEX) → adverso quando fundingRate < 0
     */
    val maxFundingRatePct: java.math.BigDecimal = java.math.BigDecimal("0.001"),
    /**
     * Alavancagem cross margin aplicada a este par na CEX (default 1x).
     *
     * Para PERP, valores > 1 reduzem o requisito de margem local para
     * `(notional / leverage) + reserva`, liberando capital para o lado DEX.
     *
     * O leverage real é propagado para a exchange pelo enforcer de startup
     * (`CexLeverageEnforcerCheck`). O bot **nunca** chama `setLeverage` no
     * hot-path — apenas consulta este campo para cálculo de margem.
     */
    val leverage: Int = 1,
)
