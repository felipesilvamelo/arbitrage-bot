package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Verifica que os feeds de preço CEX estão ativos para todos os pares configurados.
 *
 * Aguarda até 15s por qualquer provedor CEX (warm-up do WebSocket).
 * Verifica o feed de cada par ativo via [PairConfig.cexPriceFeedProductId].
 *
 * Output consolidado: `"ETH-USDT=$1842 ✅ | LINK-USDT=$13.24 ✅"`
 *
 * Falha CRITICAL se nenhum preço chegar em 15s (WebSockets desconectados).
 * Falha CRITICAL se qualquer feed de par ativo estiver ausente após o warm-up.
 */
@Component
class PriceFeedCheck(
    private val priceFeed:  PriceFeed,
    private val pairConfig: PairConfigProvider,
) : PreflightCheck {
    override val name = "PRICE_FEED"
    private val log = LoggerFactory.getLogger(PriceFeedCheck::class.java)

    override fun run(): CheckResult {
        val activeFeeds = pairConfig.activePairs()
            .map { it.cexPriceFeedProductId }
            .distinct()

        if (activeFeeds.isEmpty()) {
            return CheckResult(name, true, "nenhum par ativo configurado para verificação de feed")
        }

        // ── Warm-up: aguarda o primeiro feed CEX ativo ────────────────────────
        var anyPriceGained = false
        for (attempt in 1..15) {
            for (feedId in activeFeeds) {
                val p = priceFeed.getLatestPriceFor(feedId)
                if (p != null && p > BigDecimal.ZERO) {
                    anyPriceGained = true
                    break
                }
            }
            if (anyPriceGained) break
            if (attempt < 15) {
                log.info("[PREFLIGHT] … Feed CEX: aguardando conexões WebSocket ({}/15)", attempt)
                Thread.sleep(1_000)
            }
        }
        
        if (!anyPriceGained) {
            return CheckResult(name, false, "sem preço após 15s — WebSockets desconectados ou feeds não encontrados?")
        }

        // ── Verifica feed de cada par ativo individualmente ────────────────────
        val feedResults = mutableListOf<String>()
        val failures    = mutableListOf<String>()

        for (feedId in activeFeeds) {
            val price = priceFeed.getLatestPriceFor(feedId)
            if (price != null && price > BigDecimal.ZERO) {
                feedResults += "$feedId=\$${price.setScale(4, RoundingMode.HALF_UP)} ✅"
            } else {
                feedResults += "$feedId=indisponível ❌"
                failures    += feedId
            }
        }

        val summary = feedResults.joinToString(" | ")
        return if (failures.isEmpty()) {
            CheckResult(name, true, summary)
        } else {
            CheckResult(name, false,
                "feeds indisponíveis: ${failures.joinToString(", ")} | $summary")
        }
    }
}
