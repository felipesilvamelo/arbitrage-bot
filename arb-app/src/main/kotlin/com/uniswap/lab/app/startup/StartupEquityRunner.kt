package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.equity.EquityRecorder
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.monitor.PriceFeed
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component

/**
 * Grava um snapshot de equity (DEX + CEX) a cada inicialização do bot.
 *
 * Executa após [com.uniswap.lab.core.startup.StartupHealthCheck] (@Order 1) —
 * garantindo que os preflight checks críticos passaram e os caches de saldo
 * (SharedUsdcReserve, CexInventoryService) já foram aquecidos sem RPC adicional.
 */
@Component
@Order(2)
class StartupEquityRunner(
    private val equityRecorder: EquityRecorder,
    private val cexInventory:   CexInventoryService,
    private val sharedUsdc:     SharedUsdcReserve,
    private val priceFeed:      PriceFeed,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(StartupEquityRunner::class.java)

    override fun run(args: ApplicationArguments) {
        try {
            val cexSnap     = cexInventory.snapshot()
            val dexUsdc     = sharedUsdc.currentBalance()
            val ethPrice    = priceFeed.getLatestPriceFor("ETH-USDT")

            equityRecorder.record(
                trigger     = "STARTUP",
                dexUsdc     = dexUsdc,
                cexEth      = cexSnap?.ethBalance,
                cexUsdt     = cexSnap?.usdBalance,
                ethPriceUsd = ethPrice,
            )
        } catch (e: Exception) {
            log.warn("[EQUITY] Falha ao registrar snapshot de startup: {}", e.message)
        }
    }
}
