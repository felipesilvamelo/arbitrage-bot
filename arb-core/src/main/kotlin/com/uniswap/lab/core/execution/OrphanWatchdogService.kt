package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

/**
 * Watchdog periódico para posições ORPHAN detectadas durante operação normal.
 *
 * O [HedgeReconciliationService] só roda no startup. Este serviço cobre o gap:
 * detecta ORPHANs criados mid-session (ex: CEX exit falhou após 3 retries) e
 * alerta o operador via Telegram com urgência máxima.
 *
 * Para PERP ORPHANs, a posição CEX fica aberta sem hedge DEX — exposição direcional
 * pura que pode causar perda de capital significativa.
 *
 * Não tenta fechar automaticamente (risco de agir em estado parcialmente observado).
 * O operador deve intervir manualmente via CEX UI ou aguardar o próximo restart
 * para reconciliação completa.
 */
@Service
class OrphanWatchdogService(
    private val hedgeRepo:   HedgeRepository,
    private val cexRegistry: CexClientRegistry,
    private val telegram:    TelegramNotifier,
) {
    private val log = LoggerFactory.getLogger(OrphanWatchdogService::class.java)

    /** IDs de ORPHANs já alertados nesta sessão — evita spam de Telegram. */
    private val alertedOrphans = mutableSetOf<String>()

    @Scheduled(fixedDelayString = "\${arbitrage.orphan-watchdog.check-interval-ms:60000}")
    fun evaluate() {
        try {
            checkOrphans()
        } catch (e: Exception) {
            log.error("[ORPHAN-WATCHDOG] Exceção não tratada: {}", e.message, e)
        }
    }

    private fun checkOrphans() {
        val orphans = hedgeRepo.findAllOrphan()
        if (orphans.isEmpty()) return

        log.warn("[ORPHAN-WATCHDOG] {} posição(ões) ORPHAN detectada(s).", orphans.size)

        for (entry in orphans) {
            val entryKey = entry.id.value.toString()
            if (entryKey in alertedOrphans) continue

            val ageMinutes = Duration.between(entry.createdAt, Instant.now()).toMinutes()
            val isPerpExposure = entry.tradeType == CexTradeType.PERP

            // Verifica estado real da posição CEX quando possível
            val cexStatus = queryCexStatus(entry)

            val severity = if (isPerpExposure) "CRITICAL" else "WARNING"
            val message = buildString {
                append("[$severity] ORPHAN DETECTED — ${entry.pair}")
                append(" | direction=${entry.direction}")
                append(" | type=${entry.tradeType}")
                append(" | size=${entry.sizeBase.setScale(6, RoundingMode.HALF_UP)}")
                append(" | age=${ageMinutes}min")
                append(" | filled=${entry.filled}")
                if (cexStatus != null) append(" | cexStatus=$cexStatus")
                if (isPerpExposure) {
                    append(" | AÇÃO URGENTE: posição CEX PERP aberta sem hedge DEX!")
                }
            }

            log.error("[ORPHAN-WATCHDOG] {}", message)
            telegram.sendTradeNotification(
                side     = "ORPHAN_WATCHDOG[$severity]",
                amount   = entry.sizeBase.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "pair=${entry.pair} id=${entry.id.value}",
            )

            alertedOrphans.add(entryKey)
        }
    }

    private fun queryCexStatus(entry: HedgeEntry): String? {
        val client = cexRegistry.getClient(entry.exchangeId) ?: return null
        val orderId = entry.cexOrderId ?: return "NO_CEX_ORDER"
        return try {
            val result = client.getOrder(orderId, entry.pair)
            result.status
        } catch (e: Exception) {
            log.debug("[ORPHAN-WATCHDOG] Falha ao consultar CEX para {}: {}", entry.id.value, e.message)
            "QUERY_FAILED"
        }
    }
}
