package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.equity.EquityRecorder
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.monitor.PriceFeed
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Grava um snapshot de equity (DEX + CEX) a cada inicialização do bot.
 *
 * Arquitetura Perp-only: equity = USDC DEX + ETH DEX (gas) + USDT CEX (margem).
 * Altcoins na DEX ou na CEX não são contabilizados — a estratégia usa contratos
 * perpétuos com margem USDT e não mantém inventário físico de tokens.
 *
 * Executa após [ThresholdCalibrationRunner] (@Order 2) —
 * garantindo que os preflight checks críticos passaram e os caches de saldo
 * (SharedUsdcReserve, CexInventoryService) já foram aquecidos sem RPC adicional.
 */
@Component
@Order(3)
class StartupEquityRunner(
    private val equityRecorder: EquityRecorder,
    private val cexInventory:   CexInventoryService,
    private val sharedUsdc:     SharedUsdcReserve,
    private val priceFeed:      PriceFeed,
    private val wallet:         WalletManager,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(StartupEquityRunner::class.java)

    companion object {
        private val WEI_PER_ETH = BigDecimal("1000000000000000000")
    }

    override fun run(args: ApplicationArguments) {
        try {
            val cexSnap  = cexInventory.snapshot()
            val dexUsdc  = sharedUsdc.currentBalance()
            val ethPrice = priceFeed.getLatestPriceFor("ETH-USDT") ?: BigDecimal.ZERO

            // ── DEX ──────────────────────────────────────────────────────────
            // ETH nativo da carteira DEX (necessário para pagar gas nas swaps on-chain)
            val ethRaw = wallet.getEthBalanceRaw(wallet.walletAddress)
            val ethBal = BigDecimal(ethRaw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            val ethUsd = ethBal.multiply(ethPrice).setScale(4, RoundingMode.HALF_UP)

            // DEX: USDC (capital de compra) + ETH (reserva de gas)
            val dexTotalUsd = dexUsdc.add(ethUsd).setScale(4, RoundingMode.HALF_UP)

            // ── CEX (Perp-only) ───────────────────────────────────────────────
            // Apenas margem USDT é relevante — contratos perpétuos não exigem
            // saldo físico de altcoins na CEX. Altcoins na CEX = zero para esta estratégia.
            val cexUsdtBal  = cexSnap?.usdBalance ?: BigDecimal.ZERO
            val cexTotalUsd = cexUsdtBal.setScale(4, RoundingMode.HALF_UP)

            equityRecorder.record(
                trigger     = "STARTUP",
                dexUsdc     = dexUsdc,
                dexTotalUsd = dexTotalUsd,
                cexEth      = null,
                cexUsdt     = cexSnap?.usdBalance,
                cexTotalUsd = cexTotalUsd,
                ethPriceUsd = ethPrice.takeIf { it > BigDecimal.ZERO },
            )
        } catch (e: Exception) {
            log.warn("[EQUITY] Falha ao registrar snapshot de startup: {}", e.message)
        }
    }
}
