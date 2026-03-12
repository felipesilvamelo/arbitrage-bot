package com.uniswap.lab.core.rebalance

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.CexDeficitEvent
import com.uniswap.lab.domain.models.CexDeficitType
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

@Service
class CexLiquidityManager(
    private val cex: CexTradeClient,
    private val cexInventory: CexInventoryService,
    private val pairProvider: PairConfigProvider,
) {
    private val log = LoggerFactory.getLogger(CexLiquidityManager::class.java)

    private val queue = LinkedBlockingQueue<CexDeficitEvent>()

    @Volatile private var rebalancingUntilMs: Long = 0L

    /**
     * Publica um evento de déficit na fila. Descarta silenciosamente se ainda
     * estiver dentro do cooldown de 30s pós-rebalance.
     */
    fun publishDeficit(event: CexDeficitEvent) {
        if (System.currentTimeMillis() < rebalancingUntilMs) return
        queue.offer(event)
    }

    /**
     * Drena a fila a cada 300ms, seleciona o evento de maior déficit e dispara
     * o rebalance correspondente.
     */
    @Scheduled(fixedDelay = 300)
    fun processQueue() {
        if (queue.isEmpty()) return
        if (System.currentTimeMillis() < rebalancingUntilMs) {
            queue.clear()
            return
        }

        val pending = mutableListOf<CexDeficitEvent>()
        queue.drainTo(pending)
        if (pending.isEmpty()) return

        val event = pending.maxByOrNull { it.deficitAmount } ?: return
        runCatching { rebalance(event) }.onFailure {
            log.error("[CEX-LIQUIDITY] Erro durante rebalance de {}: {}", event.requestingPair, it.message, it)
        }
    }

    // ─── Private ──────────────────────────────────────────────────────────────

    private fun rebalance(event: CexDeficitEvent) {
        when (event.deficitType) {
            CexDeficitType.QUOTE -> rebalanceSellTokens(event.deficitAmount)
            CexDeficitType.BASE  -> rebalanceBuyToken(event.baseSymbol, event.deficitAmount)
        }
    }

    /**
     * Vende altcoins disponíveis (exceto ETH nativo) para cobrir [deficitUsdt],
     * priorizando os de maior valor em USDT.
     */
    private fun rebalanceSellTokens(deficitUsdt: BigDecimal) {
        val targetSell = deficitUsdt.multiply(BigDecimal("1.20"))
        log.info("[CEX-LIQUIDITY][QUOTE] Iniciando venda de tokens para cobrir {} USDT (alvo: {})",
            deficitUsdt.setScale(2, RoundingMode.HALF_UP),
            targetSell.setScale(2, RoundingMode.HALF_UP))

        val candidates = pairProvider.allConfiguredPairs()
            .filter { !it.baseIsNativeEth }

        data class SellCandidate(val productId: String, val symbol: String, val sellableBase: BigDecimal, val sellableUsd: BigDecimal)

        val sellable = candidates.mapNotNull { pair ->
            runCatching {
                val balance = cexInventory.refreshBaseBalance(pair.baseToken.symbol)
                    ?: cexInventory.getBaseBalance(pair.baseToken.symbol)
                    ?: BigDecimal.ZERO
                val minReserve = pair.minCexBaseReserve
                val available = balance.subtract(minReserve).max(BigDecimal.ZERO)
                if (available <= BigDecimal.ZERO) return@mapNotNull null

                val (bid, _) = cex.getBestBidAsk(pair.cexTradingProductId)
                if (bid <= BigDecimal.ZERO) return@mapNotNull null

                val usdValue = available.multiply(bid)
                SellCandidate(pair.cexTradingProductId, pair.baseToken.symbol, available, usdValue)
            }.getOrNull()
        }.sortedByDescending { it.sellableUsd }

        var remaining = targetSell
        for (candidate in sellable) {
            if (remaining <= BigDecimal.ZERO) break

            val bidAsk = runCatching { cex.getBestBidAsk(candidate.productId) }.getOrNull()
            if (bidAsk == null) continue
            val bid = bidAsk.first
            if (bid <= BigDecimal.ZERO) continue

            val baseToSell = remaining.divide(bid, 8, RoundingMode.DOWN)
                .min(candidate.sellableBase)
            if (baseToSell <= BigDecimal.ZERO) continue

            log.info("[CEX-LIQUIDITY][QUOTE] Vendendo {} {} (~{} USDT)",
                baseToSell.toPlainString(), candidate.symbol,
                baseToSell.multiply(bid).setScale(2, RoundingMode.HALF_UP))

            val result = runCatching {
                cex.placeMarketOrder(
                    productId     = candidate.productId,
                    side          = "SELL",
                    baseSize      = baseToSell,
                    quoteSize     = null,
                    clientOrderId = UUID.randomUUID().toString().replace("-", ""),
                )
            }
            if (result.isSuccess) {
                remaining = remaining.subtract(baseToSell.multiply(bid)).max(BigDecimal.ZERO)
                log.info("[CEX-LIQUIDITY][QUOTE] Ordem SELL {} enviada. Restante: {} USDT",
                    candidate.symbol, remaining.setScale(2, RoundingMode.HALF_UP))
            } else {
                log.warn("[CEX-LIQUIDITY][QUOTE] Falha ao vender {}: {}", candidate.symbol, result.exceptionOrNull()?.message)
            }
        }

        if (remaining > BigDecimal.ZERO) {
            log.warn("[CEX-LIQUIDITY][QUOTE] Não foi possível cobrir todo o déficit. Restante: {} USDT",
                remaining.setScale(2, RoundingMode.HALF_UP))
        }

        finalize()
    }

    /**
     * Compra [baseSymbol] usando USDT disponível para cobrir [deficitBase].
     * Se USDT insuficiente, dispara venda de altcoins primeiro e aguarda o
     * próximo ciclo para tentar a compra.
     */
    private fun rebalanceBuyToken(baseSymbol: String, deficitBase: BigDecimal) {
        val pair = pairProvider.allConfiguredPairs()
            .firstOrNull { it.baseToken.symbol.equals(baseSymbol, ignoreCase = true) }
        if (pair == null) {
            log.warn("[CEX-LIQUIDITY][BASE] Par não encontrado para symbol={}", baseSymbol)
            return
        }

        val targetBuy = deficitBase.multiply(BigDecimal("1.20"))
        log.info("[CEX-LIQUIDITY][BASE] Comprando {} {} (alvo: {})",
            deficitBase.setScale(8, RoundingMode.HALF_UP), baseSymbol,
            targetBuy.setScale(8, RoundingMode.HALF_UP))

        val (_, ask) = runCatching { cex.getBestBidAsk(pair.cexTradingProductId) }
            .getOrElse {
                log.warn("[CEX-LIQUIDITY][BASE] Preço indisponível para {}: {}", pair.cexTradingProductId, it.message)
                return
            }
        if (ask <= BigDecimal.ZERO) {
            log.warn("[CEX-LIQUIDITY][BASE] Ask price zero para {} — skip.", pair.cexTradingProductId)
            return
        }

        val quoteNeeded = targetBuy.multiply(ask).setScale(2, RoundingMode.UP)
        val usdtAvailable = cexInventory.cachedUsd

        if (usdtAvailable < quoteNeeded) {
            log.warn("[CEX-LIQUIDITY][BASE] USDT insuficiente para comprar {} (need={} avail={}). Vendendo altcoins primeiro.",
                baseSymbol,
                quoteNeeded.setScale(2, RoundingMode.HALF_UP),
                usdtAvailable.setScale(2, RoundingMode.HALF_UP))
            rebalanceSellTokens(quoteNeeded.subtract(usdtAvailable))
            // Não finalize() aqui — rebalanceSellTokens já faz isso e seta cooldown.
            // Próximo ciclo tentará a compra novamente.
            return
        }

        log.info("[CEX-LIQUIDITY][BASE] Comprando {} USDT de {} (ask={})",
            quoteNeeded.toPlainString(), baseSymbol, ask.toPlainString())

        runCatching {
            cex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = "BUY",
                baseSize      = null,
                quoteSize     = quoteNeeded,
                clientOrderId = UUID.randomUUID().toString().replace("-", ""),
            )
        }.onSuccess {
            log.info("[CEX-LIQUIDITY][BASE] Ordem BUY {} enviada com sucesso.", baseSymbol)
            finalize()
        }.onFailure {
            log.warn("[CEX-LIQUIDITY][BASE] Falha ao comprar {}: {}", baseSymbol, it.message)
        }
    }

    private fun finalize() {
        rebalancingUntilMs = System.currentTimeMillis() + 30_000L
        cexInventory.refreshBalances()
    }
}
