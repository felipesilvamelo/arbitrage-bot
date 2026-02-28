package com.uniswap.lab.monitor

import com.uniswap.lab.core.engine.ExecutionService
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Monitor passivo de diagnóstico que emite um "heartbeat" periódico
 * com o spread entre o preço CEX (Coinbase) e o preço DEX.
 *
 * Responsabilidade única: observabilidade. Não dispara trades.
 */
@Service
class DiagnosticHeartbeat(
    private val priceFeed: CoinbasePriceFeed,
    private val execution: ExecutionService,
) {

    private val log = LoggerFactory.getLogger(DiagnosticHeartbeat::class.java)

    /**
     * Executa a cada 10 segundos para registrar o spread CEX vs DEX.
     *
     * Mantido fora do loop crítico de 500ms do [EthArbEngine] para não
     * impactar a latência de decisão de arbitragem.
     */
    @Scheduled(fixedDelay = 10_000)
    fun heartbeat() {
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

            val spreadPct = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP)

            val cexFmt = cexPrice.setScale(2, RoundingMode.HALF_UP)
            val dexFmt = dexPrice.setScale(2, RoundingMode.HALF_UP)

            log.info(
                "[HEARTBEAT] 💓 Spread: {}% | CEX: \${} | DEX: \${}",
                spreadPct.toPlainString(),
                cexFmt.toPlainString(),
                dexFmt.toPlainString(),
            )
        } catch (ex: Exception) {
            log.warn("[HEARTBEAT] Falha ao calcular spread de diagnóstico: {}", ex.message)
        }
    }
}

