package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.equity.EquityRecorder
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.config.PairConfigProvider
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
 * Arquitetura Sensível à Estratégia (SPOT/PERP): 
 * - Se Perp-Only, apenas USD de margem e USDT na CEX.
 * - Sendo SPOT, recupera os saldos físicos que constituem o patrimônio.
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
    private val pairConfig:     PairConfigProvider,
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

            // ── CEX ───────────────────────────────────────────────
            // Margem em USDT (usada para PERP e SPOT fallback)
            val cexUsdtBal  = cexSnap?.usdBalance ?: BigDecimal.ZERO
            var cexTotalUsd = cexUsdtBal.setScale(4, RoundingMode.HALF_UP)

            // Se houverem pares SPOT operando, soma o inventário físico de base tokens
            val spotPairs = pairConfig.activePairs().filter { it.cexCandidates.any { c -> c.tradeType == com.uniswap.lab.domain.models.CexTradeType.SPOT } }
            if (spotPairs.isNotEmpty()) {
                for (pair in spotPairs) {
                    val symbol = pair.baseToken.symbol
                    val bal = cexInventory.refreshBaseBalance(symbol) ?: BigDecimal.ZERO
                    val px = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId) ?: BigDecimal.ZERO
                    val coinUsd = bal.multiply(px).setScale(4, RoundingMode.HALF_UP)
                    if (coinUsd > BigDecimal.ZERO) {
                        cexTotalUsd = cexTotalUsd.add(coinUsd)
                        log.info("[EQUITY] SPOT Detectado - Adicionando saldo CEX: {} {} = \${} ao Equity", bal, symbol, coinUsd)
                    }
                }
            }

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
