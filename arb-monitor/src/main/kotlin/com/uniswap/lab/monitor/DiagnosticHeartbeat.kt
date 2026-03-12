package com.uniswap.lab.monitor

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.PoolStateReader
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
 * Configurações disponíveis em `application.yml`:
 *   - `arbitrage.monitor.heartbeat.enabled`     → liga/desliga (default: true)
 *   - `arbitrage.monitor.heartbeat.interval-ms` → intervalo em ms (default: 10000)
 *   - `arbitrage.monitor.heartbeat.log-equity`  → exibe Equity no log (default: true)
 */
@Service
@ConditionalOnProperty(
    prefix = "arbitrage.monitor.heartbeat",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class DiagnosticHeartbeat(
    private val priceFeed:    OkxPriceFeed,
    private val poolReader:   PoolStateReader,
    private val pairProps:    PairConfigProvider,
    private val walletManager: WalletManager,
    private val props: HeartbeatProperties,
    @Value("\${arbitrage.tokens.usdc}")
    private val usdcAddress: String,
) {

    private val log = LoggerFactory.getLogger(DiagnosticHeartbeat::class.java)

    companion object {
        private val WEI_PER_ETH   = BigDecimal("1e18")
        private val USDC_DECIMALS = BigDecimal("1000000")   // 10^6
    }

    /**
     * Executa no intervalo configurado em `arbitrage.monitor.heartbeat.interval-ms` para
     * registrar o spread CEX vs DEX e (opcionalmente) o Equity estimado da carteira.
     *
     * Mantido fora do loop crítico de 500ms do EthArbEngine para não
     * impactar a latência de decisão de arbitragem.
     */
    @Scheduled(fixedRateString = "\${arbitrage.monitor.heartbeat.interval-ms:10000}")
    fun logHeartbeat() {
        try {
            val cexPrice: BigDecimal? = priceFeed.getLatestPrice()
            val ethPair = pairProps.activePairs().firstOrNull { it.baseIsNativeEth }
                ?: run {
                    log.warn("[HEARTBEAT] Par ETH/USDC não encontrado entre os pares ativos")
                    return
                }
            val dexPrice: BigDecimal? = poolReader.fetchDexPrice(ethPair)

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
                dexPrice < cexPrice -> "BUY "
                dexPrice > cexPrice -> "SELL"
                else                -> "HOLD"
            }

            val spreadPct = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP)

            val cexFmt = cexPrice.setScale(2, RoundingMode.HALF_UP)
            val dexFmt = dexPrice.setScale(2, RoundingMode.HALF_UP)

            val equityFmt = if (props.logEquity) fetchEquity(cexPrice) else null

            if (equityFmt != null) {
                log.info(
                    "[HEARTBEAT] {} | Spread: {}% | CEX: \${} | DEX: \${} | Equity: \${}",
                    side,
                    spreadPct.toPlainString(),
                    cexFmt.toPlainString(),
                    dexFmt.toPlainString(),
                    equityFmt.toPlainString(),
                )
            } else {
                log.info(
                    "[HEARTBEAT] {} | Spread: {}% | CEX: \${} | DEX: \${}",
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
     * Ativado via `arbitrage.monitor.heartbeat.log-equity=true`.
     * Erros de RPC são silenciados — retorna `null` nesses casos.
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
