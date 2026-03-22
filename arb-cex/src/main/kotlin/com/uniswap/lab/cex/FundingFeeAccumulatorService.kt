package com.uniswap.lab.cex

import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Acumulador de funding fees para posições PERP abertas.
 *
 * Problema: o campo [HedgeEntry.accumulatedFundingFees] existia no schema mas nunca era
 * atualizado. O [ExitEngineService] lia sempre null/zero, subestimando o custo real de
 * manter a posição PERP e fechando-a com P&L incorreto.
 *
 * Solução: a cada 30 minutos, para cada posição PERP em status OPEN, consulta as funding
 * bills pagas desde o último ciclo na OKX via `/api/v5/account/bills?instType=SWAP&type=8`
 * e acumula o total em [HedgeRepository.addFundingFee].
 *
 * Frequência: 30 minutos é adequado pois funding é cobrado a cada 8h. Garante que o
 * [ExitEngineService] sempre tem uma estimativa de custo atualizada no cálculo de P&L.
 *
 * Hot-path safety: este serviço NÃO é chamado pelo ArbEngine. Roda exclusivamente em
 * background via @Scheduled — não interfere com o ciclo de avaliação.
 */
@Service
class FundingFeeAccumulatorService(
    private val hedgeRepo:   HedgeRepository,
    private val cexRegistry: CexClientRegistry,
) {
    private val log = LoggerFactory.getLogger(FundingFeeAccumulatorService::class.java)

    /** Timestamp da última varredura por exchangeId:productId. */
    private val lastSweepMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Scheduled(fixedDelay = 1_800_000L) // 30 minutos
    fun accumulate() {
        val openPositions = try {
            hedgeRepo.findAllOpen()
        } catch (e: Exception) {
            log.warn("[FUNDING-ACC] Falha ao listar posições abertas: {}", e.message)
            return
        }

        val perpPositions = openPositions.filter { it.tradeType == CexTradeType.PERP }
        if (perpPositions.isEmpty()) return

        log.debug("[FUNDING-ACC] Verificando funding fees de {} posição(ões) PERP.", perpPositions.size)

        for (entry in perpPositions) {
            try {
                val client = cexRegistry.getClient(entry.exchangeId) as? OkxTradeClient ?: continue
                val sweepKey = "${entry.exchangeId}:${entry.id.value}"
                val since = lastSweepMs[sweepKey] ?: entry.createdAt.toEpochMilli()

                val fee = client.fetchFundingBillsSince(entry.pair.toCexProductId(), since)
                if (fee > BigDecimal.ZERO) {
                    val newTotal = hedgeRepo.addFundingFee(entry.id, fee)
                    log.info(
                        "[FUNDING-ACC][{}] Funding fee acumulada: +\${} | total=\${}",
                        entry.pair, fee.setScale(4, RoundingMode.HALF_UP),
                        newTotal?.setScale(4, RoundingMode.HALF_UP) ?: "N/A",
                    )
                }

                lastSweepMs[sweepKey] = System.currentTimeMillis()
            } catch (e: Exception) {
                log.warn("[FUNDING-ACC][{}] Erro ao acumular funding fee: {}", entry.pair, e.message)
            }
        }
    }

    /** Converte "ETH/USDC" → "ETH-USDT-SWAP" (aproximação — o productId real vem do HedgeEntry.pair). */
    private fun String.toCexProductId(): String =
        this.replace("/", "-").replace("USDC", "USDT") + "-SWAP"
}
