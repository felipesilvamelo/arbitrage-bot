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
     * @param reduceOnly    true ao fechar posição PERP — impede abertura de nova posição
     *                      caso estado divirja do esperado. Ignorado para SPOT.
     */
    fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
        tradeType: CexTradeType = CexTradeType.SPOT,
        reduceOnly: Boolean = false,
        /** Preço limite opcional — converte market em limit IOC para slippage protection. */
        priceLimit: BigDecimal? = null,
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

    /**
     * Retorna taxa taker real para o instType especificado.
     * Para SPOT: instType="SPOT", instId="ETH-USDT".
     * Para PERP: instType="SWAP", instId="ETH-USDT-SWAP".
     * Evita usar taxa SPOT incorretamente para contratos derivativos (fees distintos).
     */
    fun getTakerFeeRate(instType: String = "SPOT", instId: String = "ETH-USDT"): BigDecimal?

    fun cancelOrder(orderId: String): Boolean

    /**
     * Cancela uma ordem por orderId em um instrumento específico.
     *
     * Necessário para o algoritmo de order chasing (Maker Exit):
     * se a ordem Post-Only não for preenchida dentro do timeout,
     * o bot cancela e escala para uma ordem a mercado (taker).
     *
     * @param orderId   ID da ordem a cancelar
     * @param productId Instrumento (ex: "AAVEUSDT")
     * @return true se cancelada com sucesso
     */
    fun cancelOrderWithSymbol(orderId: String, productId: String): Boolean = cancelOrder(orderId)

    fun getOrderBookDepth(productId: String, levels: Int = 5): OrderBookDepth

    /**
     * Submete uma ordem LIMIT Post-Only na CEX.
     *
     * Post-Only garante que a ordem será adicionada ao book como Maker (nunca cruza o spread).
     * Se o preço cruzaria imediatamente, a exchange rejeita a ordem em vez de executá-la.
     * Resultado: taxa Maker (tipicamente 0.00%-0.02%) em vez de Taker (0.04%-0.05%).
     *
     * Usado pelo algoritmo de order chasing do ExitEngine para reduzir custos de saída:
     * 1. Posta ordem Maker no topo do book
     * 2. Monitora preenchimento (polling)
     * 3. Se não preencher no timeout, cancela e escala para taker
     *
     * @param productId     Instrumento (ex: "AAVEUSDT")
     * @param side          "BUY" ou "SELL"
     * @param baseSize      Volume em token base
     * @param price         Preço limite da ordem
     * @param clientOrderId UUID para idempotência
     * @param tradeType     [CexTradeType.SPOT] ou [CexTradeType.PERP]
     * @param reduceOnly    true para fechar posição PERP existente
     * @return [CexOrderResult] ou null se a exchange não suporta Post-Only
     */
    fun placeLimitPostOnly(
        productId: String,
        side: String,
        baseSize: BigDecimal,
        price: BigDecimal,
        clientOrderId: String,
        tradeType: CexTradeType = CexTradeType.SPOT,
        reduceOnly: Boolean = false,
    ): CexOrderResult? = null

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

    /**
     * Lê snapshot agregado da saúde da conta (equity, margem, PnL não realizado).
     *
     * Usado pelo [CexInventoryService] em scheduler dedicado (Onda 2 — leverage 2x)
     * para alimentar o `PerpMarginHealthCheck`, métricas Prometheus e alertas Telegram.
     *
     * Retorna `null` se a exchange não suportar (ex: client mock) ou se ocorrer
     * erro na consulta. Consumidores devem fail-closed quando o retorno for `null`.
     *
     * NUNCA chamar no hot-path — apenas em background via @Scheduled.
     */
    fun fetchAccountHealth(): CexAccountHealth? = null

    /**
     * Busca todas as posições em aberto na exchange (com PnL não realizado, preços de liquidação, etc).
     * Opcionalmente pode ser filtrado por produto (se a exchange exigir), senão retorna de todos.
     */
    fun fetchOpenPositions(): List<com.uniswap.lab.domain.models.CexPositionRisk> = emptyList()
}
