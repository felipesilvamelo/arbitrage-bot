package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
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
 * tenta recovery automático quando seguro (late fill detection).
 *
 * Recovery automático:
 *   1. **Late CEX fill:** Se a CEX order foi eventualmente preenchida (polling expirou antes
 *      do fill), detecta e marca como RESOLVED. SEM risco — posição já está hedgeada.
 *   2. **Alerta:** Se recovery não é possível, alerta o operador via Telegram.
 *
 * Para PERP ORPHANs, a posição CEX fica aberta sem hedge DEX — exposição direcional
 * pura que pode causar perda de capital significativa.
 */
@Service
class OrphanWatchdogService(
    private val hedgeRepo:   HedgeRepository,
    private val cexRegistry: CexClientRegistry,
    private val alertNotifier: AlertNotifier,
    @Value("\${arbitrage.orphan-watchdog.auto-recovery-enabled:true}")
    private val autoRecoveryEnabled: Boolean = true,
    @Value("\${arbitrage.orphan-watchdog.max-orphan-age-for-recovery-ms:300000}")
    private val maxOrphanAgeForRecoveryMs: Long = 300_000L,
) {
    private val log = LoggerFactory.getLogger(OrphanWatchdogService::class.java)

    /** IDs de ORPHANs já alertados nesta sessão — evita spam de Telegram. */
    private val alertedOrphans = mutableSetOf<String>()

    /** IDs de ORPHANs com recovery já tentado — evita retry loops. */
    private val recoveryAttempted = mutableSetOf<String>()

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

            // Tenta recovery automático (late fill detection)
            if (autoRecoveryEnabled && entryKey !in recoveryAttempted) {
                if (attemptLateFillRecovery(entry)) {
                    recoveryAttempted.add(entryKey)
                    continue // Recovery bem-sucedido — não alerta
                }
                recoveryAttempted.add(entryKey)
            }

            // Se já alertado, pula
            if (entryKey in alertedOrphans) continue

            val ageMinutes = Duration.between(entry.createdAt, Instant.now()).toMinutes()
            val isPerpExposure = entry.tradeType == CexTradeType.PERP

            val severity = if (isPerpExposure) "CRITICAL" else "WARNING"
            val message = buildString {
                append("[$severity] ORPHAN DETECTED — ${entry.pair}")
                append(" | direction=${entry.direction}")
                append(" | type=${entry.tradeType}")
                append(" | size=${entry.sizeBase.setScale(6, RoundingMode.HALF_UP)}")
                append(" | age=${ageMinutes}min")
                append(" | filled=${entry.filled}")
                if (entry.cexOrderId != null) append(" | cexOrderId=${entry.cexOrderId}")
                if (isPerpExposure) {
                    append(" | AÇÃO URGENTE: posição CEX PERP aberta sem hedge DEX!")
                }
                if (!autoRecoveryEnabled) {
                    append(" | auto-recovery DESABILITADO")
                }
            }

            log.error("[ORPHAN-WATCHDOG] {}", message)
            alertNotifier.sendTradeNotification(
                side     = "ORPHAN_WATCHDOG[$severity]",
                amount   = entry.sizeBase.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "pair=${entry.pair} id=${entry.id.value}",
            )

            alertedOrphans.add(entryKey)
        }
    }

    /**
     * Tenta detectar late fill da CEX (a ordem foi preenchida após o polling expirar).
     *
     * Se a ordem CEX foi preenchida, marca a posição como RESOLVED (hedgeada).
     * Este é o cenário mais comum de ORPHAN: o polling expira antes do fill,
     * mas a CEX eventualmente preenche a ordem.
     *
     * @return true se recovery bem-sucedido (posição resolvida)
     */
    private fun attemptLateFillRecovery(entry: HedgeEntry): Boolean {
        val ageMs = Duration.between(entry.createdAt, Instant.now()).toMillis()

        // Não tenta recovery de ORPHANs muito antigos (preço pode ter movido)
        if (ageMs > maxOrphanAgeForRecoveryMs) {
            log.info("[ORPHAN-WATCHDOG] ORPHAN {} muito antigo ({} min) — recovery skipped.",
                entry.id.value, ageMs / 60_000)
            return false
        }

        val cexOrderId = entry.cexOrderId ?: run {
            // Sem cexOrderId = CEX nunca foi chamada. Nada a recuperar via late fill.
            log.info("[ORPHAN-WATCHDOG] ORPHAN {} sem cexOrderId — recovery via late fill impossível.",
                entry.id.value)
            return false
        }

        val client = cexRegistry.getClient(entry.exchangeId) ?: run {
            log.warn("[ORPHAN-WATCHDOG] Exchange {} não encontrada no registry.", entry.exchangeId)
            return false
        }

        return try {
            val cexResult = client.getOrderByClientId(cexOrderId, entry.pair)
            if (cexResult != null && cexResult.filled) {
                // Late fill detectado! Verifica se fill size cobre a posição.
                if (cexResult.filledSize < entry.sizeBase) {
                    log.error(
                        "[ORPHAN-WATCHDOG] PARTIAL FILL — ORPHAN {} CEX order {} preencheu apenas " +
                        "{}/{} ({}%). Posição NÃO totalmente hedgeada — mantendo como ORPHAN para intervenção manual.",
                        entry.id.value, cexResult.orderId,
                        cexResult.filledSize.setScale(6, RoundingMode.HALF_UP),
                        entry.sizeBase.setScale(6, RoundingMode.HALF_UP),
                        cexResult.filledSize.divide(entry.sizeBase, 4, RoundingMode.HALF_UP)
                            .multiply(BigDecimal("100")).setScale(1, RoundingMode.HALF_UP),
                    )
                    alertNotifier.sendTradeNotification(
                        side     = "ORPHAN_PARTIAL_FILL[${entry.pair}]",
                        amount   = cexResult.filledSize.setScale(6, RoundingMode.HALF_UP),
                        deltaUsd = BigDecimal.ZERO,
                        totalUsd = entry.sizeBase.setScale(6, RoundingMode.HALF_UP),
                        txHash   = "fill=${cexResult.filledSize}/${entry.sizeBase}",
                    )
                    return false
                }
                // Full fill — marca como RESOLVED.
                hedgeRepo.markResolved(
                    id           = entry.id,
                    cexOrderId   = cexResult.orderId,
                    filledSize   = cexResult.filledSize,
                    avgFillPrice = cexResult.avgFillPrice,
                )
                log.warn(
                    "[ORPHAN-WATCHDOG] LATE FILL RECOVERY — ORPHAN {} resolvido! " +
                    "CEX order {} preenchida: size={} price={}. Posição agora RESOLVED.",
                    entry.id.value, cexResult.orderId,
                    cexResult.filledSize.setScale(6, RoundingMode.HALF_UP),
                    cexResult.avgFillPrice.setScale(4, RoundingMode.HALF_UP),
                )
                alertNotifier.sendTradeNotification(
                    side     = "ORPHAN_RECOVERED",
                    amount   = cexResult.filledSize.setScale(6, RoundingMode.HALF_UP),
                    deltaUsd = BigDecimal.ZERO,
                    totalUsd = BigDecimal.ZERO,
                    txHash   = "pair=${entry.pair} late_fill=${cexResult.orderId}",
                )
                true
            } else {
                log.info("[ORPHAN-WATCHDOG] ORPHAN {} — CEX order {} não preenchida (status={}).",
                    entry.id.value, cexOrderId, cexResult?.orderId ?: "NOT_FOUND")
                false
            }
        } catch (e: Exception) {
            log.warn("[ORPHAN-WATCHDOG] Falha ao consultar CEX para recovery de {}: {}",
                entry.id.value, e.message)
            false
        }
    }
}
