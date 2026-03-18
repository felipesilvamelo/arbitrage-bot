package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.CexTradeType
import java.math.BigDecimal

interface CexTradeClient {
    /** Identificador único da exchange (ex: "OKX", "BINANCE"). */
    fun exchangeId(): String

    /**
     * Submete uma ordem a mercado na CEX.
     *
     * @param productId     Instrumento (ex: "ETH-USDT", "LINK-USDT-SWAP")
     * @param side          "buy" ou "sell"
     * @param baseSize      Volume em token base (para SELL)
     * @param quoteSize     Volume em USDT (para BUY)
     * @param clientOrderId UUID para idempotência
     * @param tradeType     [CexTradeType.SPOT] (default) ou [CexTradeType.PERP].
     *                      PERP roteia para a API de derivativos da exchange.
     */
    fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
        tradeType: CexTradeType = CexTradeType.SPOT,
    ): CexOrderResult

    fun getAccountBalance(currency: String): BigDecimal

    /**
     * Consulta status de uma ordem por orderId.
     * [instId] é obrigatório para exchanges que exigem o produto (ex: OKX).
     */
    fun getOrder(orderId: String, instId: String = ""): CexOrderStatus

    /**
     * Consulta resultado de uma ordem por clientOrderId.
     * [instId] é obrigatório para exchanges que exigem o produto (ex: OKX).
     * Retorna null se não encontrada ou não preenchida.
     */
    fun getOrderByClientId(clientOrderId: String, instId: String = ""): CexOrderResult?

    fun getBestBidAsk(productId: String): Pair<BigDecimal, BigDecimal>

    fun getTakerFeeRate(): BigDecimal?

    fun cancelOrder(orderId: String): Boolean

    fun getOrderBookDepth(productId: String, levels: Int = 5): OrderBookDepth

    /**
     * Lê o funding rate atual do contrato perpétuo.
     *
     * Retorna a taxa por período de 8h como [BigDecimal] (ex: -0.0015 = -0.15%).
     * Retorna null se o produto não for PERP, se a exchange não suportar funding rates,
     * ou se ocorrer erro na consulta.
     *
     * IMPORTANTE: Esta chamada é usada apenas pelo [CexFundingRateService] em background
     * via @Scheduled — NUNCA chamar diretamente no hot-path do ArbEngine.
     */
    fun getFundingRate(productId: String): BigDecimal? = null
}
