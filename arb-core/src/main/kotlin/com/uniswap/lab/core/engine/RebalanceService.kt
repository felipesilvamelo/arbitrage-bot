package com.uniswap.lab.core.engine

import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.core.exchange.CoinbaseTradeClient
import com.uniswap.lab.core.service.TelegramService
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service
class RebalanceService(
    private val pairProps: PairArbitrageProperties,
    private val cex: CoinbaseTradeClient,
    private val cexInventory: CexInventoryService,
    private val telegram: TelegramService,
    @Value("\${arbitrage.rebalance.trade-cooldown-ms:600000}")
    private val tradeCooldownMs: Long = 600_000L,
) {
    private val log = LoggerFactory.getLogger(RebalanceService::class.java)

    // Timestamp do último trade hedgeado por par — rebalance bloqueado durante o cooldown
    private val lastTradeMs = ConcurrentHashMap<String, Long>()

    /** Chamado por [HedgedExecutionService] após cada trade confirmado com sucesso. */
    fun notifyTrade(pairId: String) {
        lastTradeMs[pairId] = System.currentTimeMillis()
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

        // Cooldown pós-trade: não rebalancear enquanto o hedge recente ainda está "assentando"
        val lastTrade = lastTradeMs[pair.id]
        if (lastTrade != null) {
            val elapsed = System.currentTimeMillis() - lastTrade
            if (elapsed < tradeCooldownMs) {
                log.debug("[REBALANCE] {} em cooldown pós-trade ({} s restantes) — skip.",
                    pair.id, (tradeCooldownMs - elapsed) / 1000)
                return
            }
        }

        // 1. Obter saldos CEX frescos
        val baseBalance = cexInventory.refreshBaseBalance(pair.baseToken.symbol)
            ?: cexInventory.getBaseBalance(pair.baseToken.symbol)
            ?: BigDecimal.ZERO
        val usdcBalance = cexInventory.cachedUsd

        // 2. Obter preço mid-market via REST
        val (bid, ask) = cex.getBestBidAsk(pair.cexTradingProductId)
        if (bid == BigDecimal.ZERO || ask == BigDecimal.ZERO) {
            log.warn("[REBALANCE] Preço indisponível para {} — skip.", pair.id)
            return
        }
        val midPrice = bid.add(ask).divide(BigDecimal.TWO, 8, RoundingMode.HALF_UP)

        // 3. Calcular proporção atual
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

        if (Math.abs(deviation) <= cfg.thresholdPct) return   // dentro do tolerado

        // 4. Calcular quanto rebalancear
        val targetBaseValue = totalValue.multiply(BigDecimal(cfg.targetBasePct))
        val deltaValue      = baseValue.subtract(targetBaseValue)  // positivo = excesso de base
        val side            = if (deviation > 0) "SELL" else "BUY"

        if (side == "SELL") {
            val baseToSell = deltaValue.divide(midPrice, pair.cexBaseDecimals, RoundingMode.DOWN)
            if (baseToSell <= BigDecimal.ZERO) return
            log.info("[REBALANCE] {} SELL {} {} ({}% -> {}%)",
                pair.id, baseToSell.toPlainString(), pair.baseToken.symbol,
                String.format("%.1f", currentBasePct * 100),
                String.format("%.0f", cfg.targetBasePct * 100),
            )
            telegram.sendTradeNotification(
                side     = "REBALANCE_SELL[${pair.id}]",
                amount   = deltaValue.abs().setScale(2, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = totalValue.setScale(2, RoundingMode.HALF_UP),
                txHash   = "CEX_REBALANCE",
            )
            cex.placeMarketOrder(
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
            telegram.sendTradeNotification(
                side     = "REBALANCE_BUY[${pair.id}]",
                amount   = usdcToBuy,
                deltaUsd = BigDecimal.ZERO,
                totalUsd = totalValue.setScale(2, RoundingMode.HALF_UP),
                txHash   = "CEX_REBALANCE",
            )
            cex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = "BUY",
                baseSize      = null,
                quoteSize     = usdcToBuy,
                clientOrderId = UUID.randomUUID().toString(),
            )
        }

        // 5. Refresh pós-rebalance
        cexInventory.refreshBaseBalance(pair.baseToken.symbol)
        cexInventory.refreshBalances()
    }
}
