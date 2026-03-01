package com.uniswap.lab.monitor

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.engine.ExecutionService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Monitor passivo de diagnóstico que emite um "heartbeat" periódico com o spread
 * entre o preço CEX (Coinbase) e o preço DEX, além do Equity estimado da carteira.
 *
 * Responsabilidade única: observabilidade. Não dispara trades.
 *
 * Pode ser desabilitado via `arbitrage.monitor.heartbeat.enabled=false`.
 * O intervalo é configurável via `arbitrage.monitor.heartbeat.interval-ms` (padrão: 10 s).
 */
@Service
@ConditionalOnProperty(
    prefix = "arbitrage.monitor.heartbeat",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class DiagnosticHeartbeat(
    private val priceFeed: CoinbasePriceFeed,
    private val execution: ExecutionService,
    private val walletManager: WalletManager,
    @Value("\${arbitrage.tokens.usdc:0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913}")
    private val usdcAddress: String,
) {

    private val log = LoggerFactory.getLogger(DiagnosticHeartbeat::class.java)

    companion object {
        private val WEI_PER_ETH   = BigDecimal("1e18")
        private val USDC_DECIMALS = BigDecimal("1000000")   // 10^6
    }

    /**
     * Executa no intervalo configurado (padrão: 10 s) para registrar o spread CEX vs DEX
     * e o Equity estimado da carteira em USD.
     *
     * Mantido fora do loop crítico de 500ms do [EthArbEngine] para não
     * impactar a latência de decisão de arbitragem.
     */
    @Scheduled(fixedRateString = "\${arbitrage.monitor.heartbeat.interval-ms:10000}")
    fun logHeartbeat() {
        try {
            val cexPrice: BigDecimal? = priceFeed.getLatestPrice()
            val dexPrice: BigDecimal? = execution.fetchDexPrice()

            if (cexPrice == null || dexPrice == null) {
                log.warn(
                    "[HEARTBEAT] Aguardando feeds — CEX ou DEX indisponíveis (cex={}, dex={})",
                    cexPrice, dexPrice,
                )
                return
            }
            if (cexPrice <= BigDecimal.ZERO) {
                log.warn("[HEARTBEAT] Preço CEX inválido ou zero: {}", cexPrice)
                return
            }

            val side = when {
                dexPrice < cexPrice -> "🟢 BUY " // Comprar na DEX (barato)
                dexPrice > cexPrice -> "🔴 SELL" // Vender na DEX (caro)
                else                -> "⚪ HOLD"
            }

            val spreadPct = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP)

            val cexFmt = cexPrice.setScale(2, RoundingMode.HALF_UP)
            val dexFmt = dexPrice.setScale(2, RoundingMode.HALF_UP)

            val equityFmt = fetchEquity(cexPrice)

            if (equityFmt != null) {
                log.info(
                    "[HEARTBEAT] 💓 {} | Spread: {}% | CEX: \${} | DEX: \${} | Equity: \${}",
                    side,
                    spreadPct.toPlainString(),
                    cexFmt.toPlainString(),
                    dexFmt.toPlainString(),
                    equityFmt.toPlainString(),
                )
            } else {
                log.info(
                    "[HEARTBEAT] 💓 {} | Spread: {}% | CEX: \${} | DEX: \${}",
                    side,
                    spreadPct.toPlainString(),
                    cexFmt.toPlainString(),
                    dexFmt.toPlainString(),
                )
            }
        } catch (ex: Exception) {
            log.warn("[HEARTBEAT] Falha ao calcular spread de diagnóstico: {}", ex.message)
        }
    }

    /**
     * Busca o Equity estimado da carteira em USD: `(ethBalance × cexPrice) + usdcBalance`.
     *
     * Erros de RPC (timeout, node instável) são silenciados para não quebrar o loop — retorna
     * `null` nesses casos e o heartbeat é emitido sem a linha de Equity.
     */
    private fun fetchEquity(cexPrice: BigDecimal): BigDecimal? = try {
        val walletAddr = walletManager.walletAddress

        val ethWei  = walletManager.getEthBalanceRaw(walletAddr)
        val ethBal  = BigDecimal(ethWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)

        val usdcRaw = walletManager.getErc20BalanceRaw(usdcAddress, walletAddr)
        val usdcBal = BigDecimal(usdcRaw).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)

        ethBal.multiply(cexPrice).add(usdcBal).setScale(2, RoundingMode.HALF_UP)
    } catch (ex: Exception) {
        log.warn("[HEARTBEAT] Erro ao buscar saldos para cálculo de Equity: {}", ex.message)
        null
    }
}
