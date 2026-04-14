package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.domain.models.CexTradeType
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Estratégia de saída CEX via ordem Maker (Post-Only) com order-chasing.
 *
 * Algoritmo de Order Chasing:
 *  1. Posta ordem Post-Only no topo do book (best ask para SELL, best bid para BUY)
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
 *  - A perna DEX de saída já foi executada ANTES desta chamada pelo
 *    [HedgedExecutionService.closeHedgePosition] (DEX primeiro, depois CEX).
 *    O fallback market garante que a posição CEX seja fechada mesmo se o maker falhar.
 *  - O timeout configurável garante que a posição não fica exposta indefinidamente.
 *  - O polling ocorre em thread daemon dedicada — não bloqueia o pool do Spring.
 */
@Component
class MakerExitStrategy(
    @Value("\${arbitrage.exit.maker-exit-enabled:false}")
    val makerExitEnabled: Boolean = false,
    @Value("\${arbitrage.exit.maker-chase-timeout-ms:3000}")
    val makerChaseTimeoutMs: Long = 3_000L,
) {
    private val log = LoggerFactory.getLogger(MakerExitStrategy::class.java)

    /**
     * Executor dedicado para o polling de ordens maker.
     * Usa thread daemon para não impedir o shutdown da JVM.
     * Não usa pool do Spring — o sleep de polling não bloqueia threads gerenciadas.
     */
    private val pollingExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "maker-exit-poller").also { it.isDaemon = true }
    }

    companion object {
        /** Intervalo de polling entre verificações do fill da ordem maker. */
        const val POLL_INTERVAL_MS = 200L
        /** Máximo de resubmissões (repricings) da ordem maker antes de forçar fallback. */
        const val MAX_REPRICE_ATTEMPTS = 5
    }

    /**
     * Resultado da tentativa de saída maker.
     *
     * @param result    Resultado da ordem preenchida (null se timeout sem fill)
     * @param usedMaker true se a ordem foi preenchida como maker
     */
    data class MakerExitResult(
        val result: CexOrderResult?,
        val usedMaker: Boolean,
    )

    /**
     * Tenta executar a saída CEX via Post-Only maker com order-chasing.
     *
     * O polling ocorre em thread daemon dedicada. O caller bloqueia no máximo
     * [makerChaseTimeoutMs] + margem de segurança antes de retornar fallback taker.
     *
     * @param cexClient       Cliente CEX do trade
     * @param productId       Instrumento (ex: "AAVEUSDT")
     * @param exitSide        "BUY" ou "SELL" (direção de saída na CEX)
     * @param size            Volume em token base
     * @param book            Order book atual (snapshot)
     * @param tradeType       SPOT ou PERP
     * @param reduceOnly      true para fechar posição PERP
     * @param cexBaseDecimals Casas decimais do token base na CEX
     * @return [MakerExitResult] com o resultado preenchido ou null para escalação a taker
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

        val future = CompletableFuture.supplyAsync(
            {
                runChase(
                    cexClient       = cexClient,
                    productId       = productId,
                    exitSide        = exitSide,
                    size            = size,
                    initialBook     = book,
                    tradeType       = tradeType,
                    reduceOnly      = reduceOnly,
                    cexBaseDecimals = cexBaseDecimals,
                )
            },
            pollingExecutor,
        )

        return try {
            // +500ms de margem sobre o timeout configurado para absorver latência de rede
            future.get(makerChaseTimeoutMs + 500L, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            log.info("[MAKER-EXIT] Chase expirou após {}ms — escalando para taker", makerChaseTimeoutMs)
            MakerExitResult(result = null, usedMaker = false)
        } catch (e: Exception) {
            future.cancel(true)
            log.warn("[MAKER-EXIT] Chase encerrado com erro: {}", e.message)
            MakerExitResult(result = null, usedMaker = false)
        }
    }

    /**
     * Implementação bloqueante do order-chasing.
     * Roda na thread daemon [pollingExecutor] — nunca no pool do Spring.
     */
    private fun runChase(
        cexClient: CexTradeClient,
        productId: String,
        exitSide: String,
        size: BigDecimal,
        initialBook: OrderBookDepth,
        tradeType: CexTradeType,
        reduceOnly: Boolean,
        cexBaseDecimals: Int,
    ): MakerExitResult {
        val sideUpper = exitSide.uppercase()
        val baseSize  = size.setScale(cexBaseDecimals, RoundingMode.DOWN)
        val startTime = System.currentTimeMillis()

        var bestPrice = selectMakerPrice(sideUpper, initialBook)
        if (bestPrice == null || bestPrice <= BigDecimal.ZERO) {
            log.debug("[MAKER-EXIT] Book vazio ou preço inválido — fallback para taker")
            return MakerExitResult(result = null, usedMaker = false)
        }

        var repriceAttempts = 0
        var currentOrderId: String? = null

        while (
            System.currentTimeMillis() - startTime < makerChaseTimeoutMs &&
            repriceAttempts < MAX_REPRICE_ATTEMPTS &&
            !Thread.currentThread().isInterrupted
        ) {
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

            // null = ordem NÃO foi ao book:
            //   • GTX rejection (preço cruzaria spread — mercado moveu entre book snapshot e post)
            //   • Exchange não suporta Post-Only para este instrumento (SPOT sem suporte)
            // Em ambos os casos: refresh book, ajusta preço e resubmete.
            // Após MAX_REPRICE_ATTEMPTS: escala para taker.
            if (postResult == null) {
                repriceAttempts++
                val freshBook = try {
                    cexClient.getOrderBookDepth(productId, levels = 5)
                } catch (e: Exception) { null }
                bestPrice = selectMakerPrice(sideUpper, freshBook ?: initialBook)
                if (bestPrice == null || bestPrice <= BigDecimal.ZERO) break
                log.debug("[MAKER-EXIT] Ordem não ao book (GTX/não suportado) — reprice #{} → {}", repriceAttempts, bestPrice)
                continue
            }

            // Ordem aceita no book — se já filled (fill imediato), retorna agora
            if (postResult.filled) {
                log.info(
                    "[MAKER-EXIT] Ordem maker preenchida imediatamente: orderId={} price={}",
                    postResult.orderId,
                    postResult.avgFillPrice.setScale(4, RoundingMode.HALF_UP),
                )
                return MakerExitResult(result = postResult, usedMaker = true)
            }

            currentOrderId = postResult.orderId

            // Polling loop: verifica fill da ordem no book
            while (
                System.currentTimeMillis() - startTime < makerChaseTimeoutMs &&
                !Thread.currentThread().isInterrupted
            ) {
                try {
                    Thread.sleep(POLL_INTERVAL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }

                val orderStatus = try {
                    cexClient.getOrder(currentOrderId, productId)
                } catch (e: Exception) {
                    log.debug("[MAKER-EXIT] Polling exceção: {}", e.message)
                    continue
                }

                if (orderStatus.status == "FILLED") {
                    // Tenta buscar dados detalhados (fee, avgFillPrice) via clientOrderId
                    val fillResult = try {
                        cexClient.getOrderByClientId(clientOrderId, productId)
                    } catch (e: Exception) {
                        log.warn(
                            "[MAKER-EXIT] getOrderByClientId falhou para ordem FILLED {} — usando dados parciais: {}",
                            currentOrderId, e.message,
                        )
                        null
                    }

                    if (fillResult != null && fillResult.filled) {
                        log.info(
                            "[MAKER-EXIT] Ordem maker preenchida: orderId={} price={} fee={}",
                            fillResult.orderId,
                            fillResult.avgFillPrice.setScale(4, RoundingMode.HALF_UP),
                            fillResult.fee.setScale(4, RoundingMode.HALF_UP),
                        )
                        return MakerExitResult(result = fillResult, usedMaker = true)
                    }

                    // getOrderByClientId falhou mas getOrder confirmou FILLED:
                    // retorna com dados parciais em vez de ignorar o fill confirmado.
                    log.warn(
                        "[MAKER-EXIT] Fill confirmado por getOrder mas getOrderByClientId indisponível " +
                        "— retornando resultado parcial para orderId={}", currentOrderId,
                    )
                    return MakerExitResult(
                        result = CexOrderResult(
                            orderId      = currentOrderId,
                            filled       = true,
                            filledSize   = orderStatus.filledSize,
                            filledValue  = BigDecimal.ZERO,
                            avgFillPrice = BigDecimal.ZERO,
                            fee          = BigDecimal.ZERO,
                        ),
                        usedMaker = true,
                    )
                }

                if (orderStatus.status in setOf("CANCELED", "EXPIRED", "REJECTED")) {
                    log.debug("[MAKER-EXIT] Ordem {} terminal sem fill: {}", currentOrderId, orderStatus.status)
                    break
                }

                // Verifica se o book se moveu — se sim, cancela e reprecia
                val freshBook = try {
                    cexClient.getOrderBookDepth(productId, levels = 5)
                } catch (e: Exception) { null }
                val newBestPrice = selectMakerPrice(sideUpper, freshBook ?: initialBook)
                if (newBestPrice != null && newBestPrice != bestPrice) {
                    log.debug("[MAKER-EXIT] Book moveu de {} para {} — repreciando", bestPrice, newBestPrice)
                    val canceled = cexClient.cancelOrderWithSymbol(currentOrderId, productId)
                    if (!canceled) {
                        log.warn(
                            "[MAKER-EXIT] Cancel falhou para {} — abortando maker chase para evitar double fill",
                            currentOrderId,
                        )
                        // Força saída do outer loop: qualquer nova submissão com a ordem antiga
                        // ainda ativa pode resultar em dois fills na mesma direção.
                        repriceAttempts = MAX_REPRICE_ATTEMPTS
                        break
                    }
                    bestPrice = newBestPrice
                    repriceAttempts++
                    break
                }
            }
        }

        // Timeout ou max reprices atingido — cancela ordem pendente e escala para taker
        if (currentOrderId != null) {
            try {
                cexClient.cancelOrderWithSymbol(currentOrderId, productId)
            } catch (e: Exception) {
                log.debug("[MAKER-EXIT] Falha ao cancelar ordem maker residual {}: {}", currentOrderId, e.message)
            }
        }

        val elapsed = System.currentTimeMillis() - startTime
        log.info("[MAKER-EXIT] Timeout após {}ms (reprices={}) — escalando para taker", elapsed, repriceAttempts)
        return MakerExitResult(result = null, usedMaker = false)
    }

    /**
     * Seleciona o preço para a ordem maker no topo do book.
     *
     * Para SELL (fechar long, ou vender spot): posta no best ask — entra na fila de vendedores.
     * Para BUY (fechar short, ou comprar spot): posta no best bid — entra na fila de compradores.
     *
     * Lógica: uma ordem maker deve RESTAR no book (não cruzar o spread).
     *  - SELL maker ao preço do best ask: vai para o topo da fila de asks (maker garantido).
     *  - SELL maker ao preço do best bid: cruza o spread → GTX rejeita (taker).
     *  - BUY maker ao preço do best bid: vai para o topo da fila de bids (maker garantido).
     *  - BUY maker ao preço do best ask: cruza o spread → GTX rejeita (taker).
     */
    internal fun selectMakerPrice(side: String, book: OrderBookDepth): BigDecimal? =
        when (side.uppercase()) {
            "SELL" -> book.bestAsk.takeIf { it > BigDecimal.ZERO }
            "BUY"  -> book.bestBid.takeIf { it > BigDecimal.ZERO }
            else   -> null
        }

    @PreDestroy
    fun shutdown() {
        pollingExecutor.shutdownNow()
    }
}
