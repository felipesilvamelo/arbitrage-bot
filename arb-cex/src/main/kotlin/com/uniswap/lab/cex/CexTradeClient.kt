package com.uniswap.lab.cex

import java.math.BigDecimal

interface CexTradeClient {
    /** Identificador único da exchange (ex: "OKX", "BINANCE"). */
    fun exchangeId(): String

    fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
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
}
