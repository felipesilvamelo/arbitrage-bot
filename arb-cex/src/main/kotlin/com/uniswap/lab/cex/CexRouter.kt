package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal

/**
 * Smart Order Router para seleção da melhor CEX a cada ciclo de arbitragem.
 *
 * Recebe uma lista de candidatos ([CexCandidate]) — cada um representando uma exchange
 * com seu respectivo order book — e seleciona aquele com o melhor preço de execução
 * para a direção do trade, baseado ESTRITAMENTE no Bid/Ask real (nunca mid-price).
 *
 * Invariante delta-neutra preservada:
 *  - DEX_SELL (vendemos na CEX): maximize [bestBid] — quem paga mais pelo token.
 *  - DEX_BUY (compramos na CEX): minimize [bestAsk] — quem vende mais barato.
 *
 * Implementação padrão: [BestBookCexRouter].
 */
interface CexRouter {

    /**
     * Seleciona o candidato com melhor preço de execução para a [direction] dada.
     *
     * @param direction Direção do trade (DEX_SELL ou DEX_BUY)
     * @param candidates Lista de exchanges candidatas com seus order books
     * @return Candidato vencedor, ou null se a lista estiver vazia
     */
    fun selectBest(
        direction:  TradeDirection,
        candidates: List<CexCandidate>,
    ): CexCandidate?

    /**
     * Candidato CEX — agrupa cliente, product ID e order book em snapshot.
     * O order book deve ter sido lido no mesmo ciclo de avaliação (sub-segundo de staleness).
     *
     * @property leverage Alavancagem cross margin do par neste exchange (default 1x).
     *                    Propagada para [com.uniswap.lab.cex.PerpMarginService] e
     *                    [com.uniswap.lab.cex.CexInventoryService.hasAdequateBalance].
     */
    data class CexCandidate(
        val client:     CexTradeClient,
        val productId:  String,
        val orderBook:  OrderBookDepth,
        val tradeType:  CexTradeType = CexTradeType.SPOT,
        val leverage:   Int = 1,
    )
}

/**
 * Implementação do [CexRouter] que seleciona a exchange com melhor bid (para DEX_SELL)
 * ou melhor ask (para DEX_BUY), comparando book real de cada candidato.
 *
 * Sem estado — thread-safe por design.
 */
class BestBookCexRouter : CexRouter {

    override fun selectBest(
        direction:  TradeDirection,
        candidates: List<CexRouter.CexCandidate>,
    ): CexRouter.CexCandidate? {
        if (candidates.isEmpty()) return null
        return when (direction) {
            // DEX_SELL → vendemos na CEX → queremos o maior Bid (mais dinheiro recebido)
            TradeDirection.DEX_SELL -> candidates.maxByOrNull { it.orderBook.bestBid }
            // DEX_BUY → compramos na CEX → queremos o menor Ask (menor custo de compra)
            TradeDirection.DEX_BUY  -> candidates.filter { it.orderBook.bestAsk > BigDecimal.ZERO }
                .minByOrNull { it.orderBook.bestAsk }
        }
    }
}
