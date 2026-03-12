package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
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
 * Executa após [com.uniswap.lab.core.startup.StartupHealthCheck] (@Order 1) —
 * garantindo que os preflight checks críticos passaram e os caches de saldo
 * (SharedUsdcReserve, CexInventoryService) já foram aquecidos sem RPC adicional.
 */
@Component
@Order(2)
class StartupEquityRunner(
    private val equityRecorder:     EquityRecorder,
    private val cexInventory:       CexInventoryService,
    private val sharedUsdc:         SharedUsdcReserve,
    private val priceFeed:          PriceFeed,
    private val wallet:             WalletManager,
    private val pairConfigProvider: PairConfigProvider,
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
            // ETH nativo da carteira DEX
            val ethRaw = wallet.getEthBalanceRaw(wallet.walletAddress)
            val ethBal = BigDecimal(ethRaw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            val ethUsd = ethBal.multiply(ethPrice).setScale(4, RoundingMode.HALF_UP)

            // Tokens ERC-20 de cada par ativo (LINK, cbETH, DEGEN, etc.)
            var dexAltTokensUsd = BigDecimal.ZERO
            for (pair in pairConfigProvider.activePairs()) {
                if (pair.baseIsNativeEth) continue
                val price = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId) ?: continue
                val raw   = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
                val bal   = BigDecimal(raw).divide(
                    BigDecimal.TEN.pow(pair.baseToken.decimals),
                    pair.baseToken.decimals, RoundingMode.HALF_UP,
                )
                dexAltTokensUsd = dexAltTokensUsd.add(bal.multiply(price))
            }

            val dexTotalUsd = dexUsdc.add(ethUsd).add(dexAltTokensUsd)
                .setScale(4, RoundingMode.HALF_UP)

            // ── CEX ──────────────────────────────────────────────────────────
            val cexEthBal  = cexSnap?.ethBalance ?: BigDecimal.ZERO
            val cexUsdtBal = cexSnap?.usdBalance ?: BigDecimal.ZERO
            val cexEthUsd  = cexEthBal.multiply(ethPrice).setScale(4, RoundingMode.HALF_UP)

            // Tokens altcoin na carteira CEX (LINK, cbETH, etc.)
            var cexAltTokensUsd = BigDecimal.ZERO
            for (pair in pairConfigProvider.activePairs()) {
                if (pair.baseIsNativeEth) continue
                val price = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId) ?: continue
                val bal   = cexInventory.refreshBaseBalance(pair.baseToken.symbol) ?: continue
                cexAltTokensUsd = cexAltTokensUsd.add(bal.multiply(price))
            }

            val cexTotalUsd = cexEthUsd.add(cexUsdtBal).add(cexAltTokensUsd)
                .setScale(4, RoundingMode.HALF_UP)

            equityRecorder.record(
                trigger     = "STARTUP",
                dexUsdc     = dexUsdc,
                dexTotalUsd = dexTotalUsd,
                cexEth      = cexSnap?.ethBalance,
                cexUsdt     = cexSnap?.usdBalance,
                cexTotalUsd = cexTotalUsd,
                ethPriceUsd = ethPrice.takeIf { it > BigDecimal.ZERO },
            )
        } catch (e: Exception) {
            log.warn("[EQUITY] Falha ao registrar snapshot de startup: {}", e.message)
        }
    }
}
