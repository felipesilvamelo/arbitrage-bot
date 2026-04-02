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
 * Fluxo:
 * 1. Aguarda até 15s pelo ETH-USDT (warm-up do WebSocket OKX).
 * 2. Após o warm-up, verifica o feed de cada par ativo via [PairConfig.cexPriceFeedProductId].
 *    ETH-USDT já está coberto pelo warm-up — apenas pares distintos são verificados em seguida.
 *
 * Output consolidado: `"ETH-USDT=$1842 ✅ | LINK-USDT=$13.24 ✅"`
 *
 * Falha CRITICAL se o feed ETH-USDT não chegar em 15s (WebSocket desconectado).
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
        // ── Warm-up: aguarda feed ETH-USDT (WebSocket OKX) ────────────────────
        var ethPrice: BigDecimal? = null
        for (attempt in 1..15) {
            ethPrice = priceFeed.getLatestPrice()
            if (ethPrice != null && ethPrice > BigDecimal.ZERO) break
            if (attempt < 15) {
                log.info("[PREFLIGHT] … Feed CEX: aguardando WebSocket OKX ({}/15)", attempt)
                Thread.sleep(1_000)
            }
        }
        if (ethPrice == null || ethPrice <= BigDecimal.ZERO)
            return CheckResult(name, false, "sem preço após 15s — WebSocket OKX desconectado?")

        // ── Verifica feed de cada par ativo ────────────────────────────────────
        val feedResults = mutableListOf<String>()
        val failures    = mutableListOf<String>()

        // ETH-USDT já validado no warm-up
        feedResults += "ETH-USDT=\$${ethPrice.setScale(2, RoundingMode.HALF_UP)} ✅"

        // Pares distintos (exclui ETH-USDT já verificado)
        val pairsToCheck = pairConfig.activePairs()
            .distinctBy { it.cexPriceFeedProductId }
            .filter { it.cexPriceFeedProductId != "ETH-USDT" }

        for (pair in pairsToCheck) {
            val price = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)
            if (price != null && price > BigDecimal.ZERO) {
                feedResults += "${pair.cexPriceFeedProductId}=\$${price.setScale(4, RoundingMode.HALF_UP)} ✅"
            } else {
                feedResults += "${pair.cexPriceFeedProductId}=indisponível ❌"
                failures    += pair.cexPriceFeedProductId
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
