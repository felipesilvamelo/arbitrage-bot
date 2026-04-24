package com.uniswap.lab.core.rebalance

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Async
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service
class RebalanceService(
    private val pairProps:    PairArbitrageProperties,
    private val cex:          CexTradeClient,
    private val cexRegistry:  CexClientRegistry,
    private val cexInventory: CexInventoryService,
    private val alertNotifier: AlertNotifier,
    @Value("\${arbitrage.rebalance.trade-cooldown-ms:600000}")
    private val tradeCooldownMs: Long = 600_000L,
) {
    private val log = LoggerFactory.getLogger(RebalanceService::class.java)

    // Timestamp do último trade hedgeado por par — rebalance bloqueado durante o cooldown
    private val lastTradeMs = ConcurrentHashMap<String, Long>()

    /** Registra o timestamp do último trade para cooldown pós-trade do rebalanceamento. */
    fun notifyTrade(pairId: String) {
        lastTradeMs[pairId] = System.currentTimeMillis()
    }

    /** Atualiza o cooldown de rebalanceamento quando um trade de sucesso é confirmado. */
    @Async
    @EventListener
    fun onTradeResult(event: TradeResultEvent) {
        if (event.status == TradeStatus.SUCCESS) notifyTrade(event.pairId)
    }

    @Scheduled(fixedDelayString = "\${arbitrage.rebalance.check-interval-ms:300000}")
    fun checkAndRebalance() {
        pairProps.activePairs()
            .filter { it.rebalance != null }
            .forEach { pair ->
                runCatching { rebalancePair(pair) }.onFailure {
                    log.error("[REBALANCE] Erro ao verificar {}: {}", pair.id, it.message, it)
                }
            }
    }

    private fun rebalancePair(pair: PairConfig) {
        val cfg = pair.rebalance ?: return

        val lastTrade = lastTradeMs[pair.id]
        if (lastTrade != null) {
            val elapsed = System.currentTimeMillis() - lastTrade
            if (elapsed < tradeCooldownMs) {
                log.debug("[REBALANCE] {} em cooldown pós-trade ({} s restantes) — skip.",
                    pair.id, (tradeCooldownMs - elapsed) / 1000)
                return
            }
        }

        val baseBalance = cexInventory.refreshBaseBalance(pair.baseToken.symbol)
            ?: cexInventory.getBaseBalance(pair.baseToken.symbol)
            ?: BigDecimal.ZERO
        val usdcBalance = cexInventory.cachedUsd

        // Usa a exchange primária do par; fallback para o cliente padrão injetado
        val pairCex = pair.cexCandidates.firstOrNull()?.exchangeId
            ?.let { cexRegistry.getClient(it) } ?: cex

        val book = cexRegistry.getBook(pairCex.exchangeId(), pair.cexTradingProductId)
        
        val (bid, ask) = try {
            if (book != null && book.bids.isNotEmpty() && book.asks.isNotEmpty()) {
                Pair(book.bids.first().price, book.asks.first().price)
            } else {
                pairCex.getBestBidAsk(pair.cexTradingProductId)
            }
        } catch (e: Exception) {
            log.warn("[REBALANCE] Falha ao obter bid/ask via WS & REST para {}: {}", pair.id, e.message)
            return
        }

        if (bid == BigDecimal.ZERO || ask == BigDecimal.ZERO) {
            log.warn("[REBALANCE] Preço indisponível para {} — skip.", pair.id)
            return
        }
        val midPrice = bid.add(ask).divide(BigDecimal.TWO, 8, RoundingMode.HALF_UP)

        val baseValue  = baseBalance.multiply(midPrice)
        val totalValue = baseValue.add(usdcBalance)
        if (totalValue <= BigDecimal.ZERO) {
            log.warn("[REBALANCE] Portfólio vazio para {} — skip.", pair.id)
            return
        }

        val currentBasePct = baseValue.divide(totalValue, 6, RoundingMode.HALF_UP).toDouble()
        val deviation      = currentBasePct - cfg.targetBasePct

        log.debug("[REBALANCE] {} base={} usdc={} mid={} pct={}% alvo={}%±{}%",
            pair.id,
            baseBalance.setScale(4, RoundingMode.HALF_UP),
            usdcBalance.setScale(2, RoundingMode.HALF_UP),
            midPrice,
            String.format("%.1f", currentBasePct * 100),
            String.format("%.0f", cfg.targetBasePct * 100),
            String.format("%.0f", cfg.thresholdPct * 100),
        )

        if (Math.abs(deviation) <= cfg.thresholdPct) return

        val targetBaseValue = totalValue.multiply(BigDecimal(cfg.targetBasePct))
        val deltaValue      = baseValue.subtract(targetBaseValue)
        val side            = if (deviation > 0) "SELL" else "BUY"

        if (side == "SELL") {
            val baseToSell = deltaValue.divide(midPrice, pair.cexBaseDecimals, RoundingMode.DOWN)
            if (baseToSell <= BigDecimal.ZERO) return
            log.info("[REBALANCE] {} SELL {} {} ({}% -> {}%)",
                pair.id, baseToSell.toPlainString(), pair.baseToken.symbol,
                String.format("%.1f", currentBasePct * 100),
                String.format("%.0f", cfg.targetBasePct * 100),
            )
            alertNotifier.sendTradeNotification(
                side     = "REBALANCE_SELL[${pair.id}]",
                amount   = deltaValue.abs().setScale(2, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = totalValue.setScale(2, RoundingMode.HALF_UP),
                txHash   = "CEX_REBALANCE",
            )
            pairCex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = "SELL",
                baseSize      = baseToSell,
                quoteSize     = null,
                clientOrderId = UUID.randomUUID().toString(),
            )
        } else {
            val usdcToBuy = deltaValue.abs().setScale(2, RoundingMode.HALF_UP)
            if (usdcToBuy <= BigDecimal.ZERO) return
            log.info("[REBALANCE] {} BUY ~{} USDC de {} ({}% -> {}%)",
                pair.id, usdcToBuy.toPlainString(), pair.baseToken.symbol,
                String.format("%.1f", currentBasePct * 100),
                String.format("%.0f", cfg.targetBasePct * 100),
            )
            alertNotifier.sendTradeNotification(
                side     = "REBALANCE_BUY[${pair.id}]",
                amount   = usdcToBuy,
                deltaUsd = BigDecimal.ZERO,
                totalUsd = totalValue.setScale(2, RoundingMode.HALF_UP),
                txHash   = "CEX_REBALANCE",
            )
            pairCex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = "BUY",
                baseSize      = null,
                quoteSize     = usdcToBuy,
                clientOrderId = UUID.randomUUID().toString(),
            )
        }

        cexInventory.refreshBaseBalance(pair.baseToken.symbol)
        cexInventory.refreshBalances()
    }
}
