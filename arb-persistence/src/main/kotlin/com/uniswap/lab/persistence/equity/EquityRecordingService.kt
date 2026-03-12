package com.uniswap.lab.persistence.equity

import com.uniswap.lab.core.equity.EquityRecorder
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode.HALF_UP
import java.util.UUID

@Service
class EquityRecordingService(
    private val repo: EquitySnapshotJpaRepository,
) : EquityRecorder {

    private val log = LoggerFactory.getLogger(EquityRecordingService::class.java)

    @Async
    override fun record(
        trigger:       String,
        dexUsdc:       BigDecimal?,
        dexTotalUsd:   BigDecimal?,
        cexEth:        BigDecimal?,
        cexUsdt:       BigDecimal?,
        cexTotalUsd:   BigDecimal?,
        ethPriceUsd:   BigDecimal?,
        sourceTradeId: UUID?,
    ) {
        try {
            val dexTotal = dexTotalUsd?.setScale(4, HALF_UP) ?: dexUsdc?.setScale(4, HALF_UP)
            val cexTotal = cexTotalUsd?.setScale(4, HALF_UP) ?: run {
                val cexEthUsd = if (cexEth != null && ethPriceUsd != null)
                                    cexEth.multiply(ethPriceUsd).setScale(4, HALF_UP)
                                else null
                sumNullable(cexEthUsd, cexUsdt)
            }
            val totalUsd = sumNullable(dexTotal, cexTotal)

            repo.save(EquitySnapshotJpaEntity(
                trigger       = trigger,
                dexUsdc       = dexUsdc,
                dexTotalUsd   = dexTotal,
                cexEth        = cexEth,
                cexUsdt       = cexUsdt,
                cexTotalUsd   = cexTotal,
                ethPriceUsd   = ethPriceUsd,
                totalUsd      = totalUsd,
                sourceTradeId = sourceTradeId,
            ))

            log.info(
                "[EQUITY] Snapshot gravado  trigger={}  trade={}  dex_usdc=\${}  cex_total=\${}  total=\${}",
                trigger,
                sourceTradeId ?: "—",
                dexUsdc?.setScale(2, HALF_UP),
                cexTotal?.setScale(2, HALF_UP),
                totalUsd?.setScale(2, HALF_UP),
            )
        } catch (e: Exception) {
            log.error("[EQUITY] Falha ao gravar snapshot: {}", e.message)
        }
    }

    private fun sumNullable(a: BigDecimal?, b: BigDecimal?): BigDecimal? = when {
        a == null && b == null -> null
        a == null -> b
        b == null -> a
        else -> a.add(b).setScale(4, HALF_UP)
    }
}
