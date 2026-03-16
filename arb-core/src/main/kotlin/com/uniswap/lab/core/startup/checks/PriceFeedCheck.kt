package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class PriceFeedCheck(private val priceFeed: PriceFeed) : PreflightCheck {
    override val name = "PRICE_FEED"
    private val log = LoggerFactory.getLogger(PriceFeedCheck::class.java)

    override fun run(): CheckResult {
        for (attempt in 1..15) {
            val price = priceFeed.getLatestPrice()
            if (price != null && price > BigDecimal.ZERO)
                return CheckResult(name, true,
                    "ETH-USDT = \$${price.setScale(2, RoundingMode.HALF_UP)} (feed CEX ativo)")
            if (attempt < 15) {
                log.info("[PREFLIGHT] … Feed CEX: aguardando WebSocket OKX ({}/15)", attempt)
                Thread.sleep(1_000)
            }
        }
        return CheckResult(name, false, "sem preço após 15s — WebSocket OKX desconectado?")
    }
}
