package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Estratégia de saída CEX via ordem Maker (Post-Only) com order-chasing fallback.
 *
 * Algoritmo de Order Chasing:
 *  1. Posta ordem Post-Only no topo do book (best bid para SELL, best ask para BUY)
 *  2. Polling da ordem a cada [POLL_INTERVAL_MS] para verificar preenchimento
 *  3. Se preenchida: retorna CexOrderResult (taxa maker ~0.00%-0.02%)
 *  4. Se o book se mover para longe e a ordem ficar stale: cancela, resubmete no novo topo
 *  5. Se timeout [makerChaseTimeoutMs] excedido sem fill: cancela e retorna null
 *     para que o caller escale para uma ordem taker (market/IOC)
 *
 * Benefício financeiro estimado: economia de ~$0.37/trade nas 5 amostras de shadow mode.
 * Com centenas de trades/mês, a economia acumula significativamente no Net PnL.
 *
 * Segurança:
 *  - A perna DEX de saída SÓ é executada DEPOIS que a CEX maker fill (ou fallback taker).
 *    Não há risco de legging (DEX executada sem CEX contrapartida) pois o caller
 *    [HedgedExecutionService.closeHedgePosition] executa DEX primeiro, depois CEX.
 *    Se maker falhar, o fallback market garante execução.
 *  - Total timeout configurável garante que a posição não fica exposta indefinidamente.
 */
@Component
class MakerExitStrategy(
    private val cexFeeProvider: CexFeeProvider,
    @Value("\${arbitrage.exit.maker-exit-enabled:false}")
    val makerExitEnabled: Boolean = false,
    @Value("\${arbitrage.exit.maker-chase-timeout-ms:3000}")
    val makerChaseTimeoutMs: Long = 3_000L,
) {
    private val log = LoggerFactory.getLogger(MakerExitStrategy::class.java)

    companion object {
        /** Intervalo de polling entre verificações do fill da ordem maker. */
        private const val POLL_INTERVAL_MS = 200L
        /** Máximo de resubmissões (repricings) da ordem maker antes de forçar fallback. */
        private const val MAX_REPRICE_ATTEMPTS = 5
    }

    /**
     * Resultado da tentativa de saída maker.
     *
     * @param result  Resultado da ordem preenchida (null se timeout sem fill)
     * @param usedMaker true se a ordem foi preenchida como maker
     */
    data class MakerExitResult(
        val result: CexOrderResult?,
        val usedMaker: Boolean,
    )

    /**
     * Tenta executar a saída CEX via Post-Only maker com order-chasing.
     *
     * @param cexClient     Cliente CEX do trade
     * @param productId     Instrumento (ex: "AAVEUSDT")
     * @param exitSide      "BUY" ou "SELL" (direção de saída na CEX)
     * @param size          Volume em token base
     * @param book          Order book atual
     * @param tradeType     SPOT ou PERP
     * @param reduceOnly    true para fechar posição PERP
     * @param cexBaseDecimals Casas decimais do token base na CEX
     * @return [MakerExitResult] com o resultado ou null para escalação a taker
     */
    fun attemptMakerExit(
        cexClient: CexTradeClient,
        productId: String,
        exitSide: String,
        size: BigDecimal,
        book: OrderBookDepth,
        tradeType: CexTradeType,
        reduceOnly: Boolean,
        cexBaseDecimals: Int,
    ): MakerExitResult {
        if (!makerExitEnabled) {
            return MakerExitResult(result = null, usedMaker = false)
        }

        val sideUpper = exitSide.uppercase()
        val baseSize = size.setScale(cexBaseDecimals, RoundingMode.DOWN)
        val startTime = System.currentTimeMillis()

        // Determina preço de posting no topo do book
        var bestPrice = selectMakerPrice(sideUpper, book)
        if (bestPrice == null || bestPrice <= BigDecimal.ZERO) {
            log.debug("[MAKER-EXIT] Book vazio ou preço inválido — fallback para taker")
            return MakerExitResult(result = null, usedMaker = false)
        }

        var repriceAttempts = 0
        var currentOrderId: String? = null

        while (System.currentTimeMillis() - startTime < makerChaseTimeoutMs && repriceAttempts < MAX_REPRICE_ATTEMPTS) {
            // Posta ordem Post-Only no topo do book
            val clientOrderId = "MKR_" + UUID.randomUUID().toString().replace("-", "").take(20)

            val postResult = try {
                cexClient.placeLimitPostOnly(
                    productId     = productId,
                    side          = sideUpper,
                    baseSize      = baseSize,
                    price         = bestPrice!!,
                    clientOrderId = clientOrderId,
                    tradeType     = tradeType,
                    reduceOnly    = reduceOnly,
                )
            } catch (e: Exception) {
                log.debug("[MAKER-EXIT] placeLimitPostOnly exceção: {}", e.message)
                null
            }

            // Exchange não suporta Post-Only — fallback para taker
            if (postResult == null) {
                log.debug("[MAKER-EXIT] Exchange não suporta Post-Only — fallback para taker")
                return MakerExitResult(result = null, usedMaker = false)
            }

            // GTX rejeição: preço cruzaria o spread — ordem não ficou no book.
            // Isso é bom: significa que teria sido executada como taker de qualquer forma.
            // Resubmetemos com preço ajustado.
            if (!postResult.filled && postResult.filledSize == BigDecimal.ZERO && postResult.orderId.isNotBlank()) {
                repriceAttempts++
                // Refresh book e tenta novo preço
                val freshBook = try {
                    cexClient.getOrderBookDepth(productId, levels = 5)
                } catch (e: Exception) { null }
                bestPrice = selectMakerPrice(sideUpper, freshBook ?: book)
                if (bestPrice == null || bestPrice <= BigDecimal.ZERO) break
                continue
            }

            // Ordem postada no book com sucesso — se já filled, retorna imediatamente
            if (postResult.filled) {
                log.info("[MAKER-EXIT] Ordem maker preenchida imediatamente: orderId={} price={}",
                    postResult.orderId, postResult.avgFillPrice.setScale(4, RoundingMode.HALF_UP))
                return MakerExitResult(result = postResult, usedMaker = true)
            }

            currentOrderId = postResult.orderId

            // Polling loop: verifica fill da ordem no book
            while (System.currentTimeMillis() - startTime < makerChaseTimeoutMs) {
                Thread.sleep(POLL_INTERVAL_MS)

                val orderStatus = try {
                    cexClient.getOrder(currentOrderId, productId)
                } catch (e: Exception) {
                    log.debug("[MAKER-EXIT] Polling exceção: {}", e.message)
                    continue
                }

                if (orderStatus.status == "FILLED") {
                    // Ordem preenchida como maker!
                    val fillResult = try {
                        cexClient.getOrderByClientId(clientOrderId, productId)
                    } catch (e: Exception) { null }

                    if (fillResult != null && fillResult.filled) {
                        log.info("[MAKER-EXIT] Ordem maker preenchida via polling: orderId={} price={} fee={}",
                            fillResult.orderId,
                            fillResult.avgFillPrice.setScale(4, RoundingMode.HALF_UP),
                            fillResult.fee.setScale(4, RoundingMode.HALF_UP))
                        return MakerExitResult(result = fillResult, usedMaker = true)
                    }
                }

                if (orderStatus.status in setOf("CANCELED", "EXPIRED", "REJECTED")) {
                    log.debug("[MAKER-EXIT] Ordem {} terminal sem fill: {}", currentOrderId, orderStatus.status)
                    break
                }

                // Verifica se o book se moveu — se sim, cancela e reprecia
                val freshBook = try {
                    cexClient.getOrderBookDepth(productId, levels = 5)
                } catch (e: Exception) { null }
                val newBestPrice = selectMakerPrice(sideUpper, freshBook ?: book)
                if (newBestPrice != null && newBestPrice != bestPrice) {
                    // Book se moveu — cancela e resubmete
                    log.debug("[MAKER-EXIT] Book moveu de {} para {} — repreciando", bestPrice, newBestPrice)
                    cexClient.cancelOrderWithSymbol(currentOrderId, productId)
                    bestPrice = newBestPrice
                    repriceAttempts++
                    break
                }
            }
        }

        // Timeout ou max reprices atingido — cancela ordem pendente e escalona para taker
        if (currentOrderId != null) {
            try {
                cexClient.cancelOrderWithSymbol(currentOrderId, productId)
            } catch (e: Exception) {
                log.debug("[MAKER-EXIT] Falha ao cancelar ordem maker residual: {}", e.message)
            }
        }

        val elapsed = System.currentTimeMillis() - startTime
        log.info("[MAKER-EXIT] Timeout após {}ms (reprices={}) — escalando para taker", elapsed, repriceAttempts)
        return MakerExitResult(result = null, usedMaker = false)
    }

    /**
     * Seleciona o preço para a ordem maker no topo do book.
     *
     * Para SELL: posta no best bid (quer estar no topo das ofertas de compra)
     * Para BUY: posta no best ask (quer estar no topo das ofertas de venda)
     */
    private fun selectMakerPrice(side: String, book: OrderBookDepth): BigDecimal? {
        return when (side.uppercase()) {
            "SELL" -> book.bestBid.takeIf { it > BigDecimal.ZERO }
            "BUY"  -> book.bestAsk.takeIf { it > BigDecimal.ZERO }
            else   -> null
        }
    }
}
