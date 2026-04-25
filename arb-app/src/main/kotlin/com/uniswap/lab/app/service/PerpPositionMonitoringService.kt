package com.uniswap.lab.app.service

import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.CexPositionRisk
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PerpPositionSnapshot
import com.uniswap.lab.domain.trade.CexPositionRepository
import com.uniswap.lab.domain.trade.CexSymbolResolver
import com.uniswap.lab.domain.trade.PerpPositionSnapshotRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Camada 2 do monitoramento de posições PERP: gera trilha temporal com
 * derivados (proximidade de liquidação, PnL estimado, velocidade do buffer)
 * e dispara alertas operacionais.
 *
 * Lê:
 *   - `HedgeRepository.findAllOpen()`  → hedges PERP do journal local.
 *   - `CexPositionRepository`          → estado remoto (camada 1, alimentada
 *                                         pelo [CexPositionSyncService]).
 *
 * Escreve:
 *   - `PerpPositionSnapshotRepository` → snapshot append-only.
 *
 * Alerta (via [AlertNotifier.sendOperationalAlert]):
 *   - CRITICAL se `liqBufferPct < minLiqBufferCriticalPct` (default 10%).
 *   - WARNING  se `liqBufferPct < minLiqBufferWarningPct`  (default 20%),
 *     com throttling por hedge para evitar spam (1 alerta/15min).
 *
 * Hot-path safety: roda em @Scheduled, NÃO é chamado pelo ArbEngine.
 */
@Service
@ConditionalOnProperty(name = ["arbitrage.perp-position-monitor.enabled"], havingValue = "true")
class PerpPositionMonitoringService(
    private val hedgeRepository: HedgeRepository,
    private val cexPositionRepository: CexPositionRepository,
    private val snapshotRepository: PerpPositionSnapshotRepository,
    private val alertNotifier: AlertNotifier,
    private val symbolResolver: CexSymbolResolver,
    @Value("\${arbitrage.perp-position-monitor.min-liq-buffer-warning-pct:0.20}")
    private val warnThreshold: BigDecimal,
    @Value("\${arbitrage.perp-position-monitor.min-liq-buffer-critical-pct:0.10}")
    private val criticalThreshold: BigDecimal,
    @Value("\${arbitrage.perp-position-monitor.alert-throttle-ms:900000}") // 15 min
    private val alertThrottleMs: Long,
    @Value("\${arbitrage.perp-position-monitor.snapshot-retention-days:14}")
    private val retentionDays: Long,
) {
    private val log = LoggerFactory.getLogger(PerpPositionMonitoringService::class.java)

    /** Timestamp do último alerta enviado por hedge, para throttling. */
    private val lastAlertMs = ConcurrentHashMap<UUID, Long>()

    @Scheduled(fixedDelayString = "\${arbitrage.perp-position-monitor.interval-ms:15000}")
    fun snapshot() {
        val openPerps = try {
            hedgeRepository.findAllOpen().filter { it.tradeType == CexTradeType.PERP && !it.isShadow }
        } catch (e: Exception) {
            log.warn("[PERP-MON] Falha ao listar hedges abertos: {}", e.message)
            return
        }
        if (openPerps.isEmpty()) return

        // Indexa camada 1 por (exchangeId, símbolo normalizado) para O(1).
        val cexByKey: Map<Pair<String, String>, CexPositionRisk> = buildCexIndex()

        val now = Instant.now()
        for (hedge in openPerps) {
            try {
                val cex = findMatchingCexPosition(hedge, cexByKey)
                if (cex == null) {
                    log.warn(
                        "[PERP-MON] Hedge {} ({}/{}) aberto mas sem posição CEX correspondente — " +
                            "possível órfã silenciosa ou símbolo não casou.",
                        hedge.id.value, hedge.exchangeId, hedge.pair,
                    )
                    continue
                }
                writeSnapshotAndAlert(hedge, cex, now)
            } catch (e: Exception) {
                log.warn("[PERP-MON] Falha ao gerar snapshot do hedge {}: {}", hedge.id.value, e.message)
            }
        }

        pruneOldSnapshots(now)
        // Evita crescimento indefinido dos mapas in-memory: ao final do tick,
        // descartamos amostras/throttles de hedges que já não estão mais abertos.
        val liveIds = openPerps.map { it.id.value }.toSet()
        lastSample.keys.retainAll(liveIds)
        lastAlertMs.keys.retainAll(liveIds)
    }

    private fun buildCexIndex(): Map<Pair<String, String>, CexPositionRisk> {
        val all = try {
            cexPositionRepository.findAll()
        } catch (e: Exception) {
            log.warn("[PERP-MON] Falha ao ler cex_open_positions: {}", e.message)
            emptyList()
        }
        return all.associateBy { it.exchangeId to it.symbol.normalizeSymbol() }
    }

    private fun findMatchingCexPosition(
        hedge: HedgeEntry,
        cexByKey: Map<Pair<String, String>, CexPositionRisk>,
    ): CexPositionRisk? {
        // 1) matchedHedgeId (preenchido pelo CexPositionSyncService)
        val hedgeIdStr = hedge.id.value.toString()
        cexByKey.values.firstOrNull { it.matchedHedgeId == hedgeIdStr }?.let { return it }
        // 2) resolve via pair_cex_configs.product_id → pairId
        cexByKey.values.firstOrNull {
            it.exchangeId == hedge.exchangeId &&
                symbolResolver.resolvePairId(it.exchangeId, it.symbol) == hedge.pair
        }?.let { return it }
        // 3) fallback por símbolo normalizado (ambiente legado/test)
        val norm = hedge.pair.normalizeSymbol()
        return cexByKey[hedge.exchangeId to norm]
    }

    private fun String.normalizeSymbol(): String =
        replace("-SWAP", "").replace("-", "").replace("/", "").uppercase()

    private fun writeSnapshotAndAlert(
        hedge: HedgeEntry,
        cex: CexPositionRisk,
        now: Instant,
    ) {
        val liqBuffer = computeLiqBufferPct(cex.markPrice, cex.liquidationPrice)
        val velocity = computeVelocity(hedge.id.value, liqBuffer, now)
        val estimatedNetPnl = computeEstimatedNetPnl(hedge, cex)

        val snapshot = PerpPositionSnapshot(
            hedgeId                  = hedge.id.value,
            snapshotTs               = now,
            exchangeId               = cex.exchangeId,
            symbol                   = cex.symbol,
            positionAmt              = cex.positionAmt,
            markPrice                = cex.markPrice,
            liquidationPrice         = cex.liquidationPrice,
            unrealizedPnlUsd         = cex.unRealizedProfit,
            leverage                 = cex.leverage,
            isolatedMarginUsd        = cex.isolatedMargin,
            liqBufferPct             = liqBuffer,
            accumulatedFundingUsd    = hedge.accumulatedFundingFees,
            entryCexFeeUsd           = hedge.entryCexFeeUsd,
            estimatedNetPnlUsd       = estimatedNetPnl,
            liqBufferVelocityPctMin  = velocity,
        )
        snapshotRepository.save(snapshot)

        maybeEmitAlert(hedge, cex, liqBuffer, velocity, estimatedNetPnl)
    }

    /**
     * |mark - liq| / mark. `null` se mark inválido (≤ 0) ou liq zerado
     * (PERP isolado sem liquidação calculada ainda).
     */
    private fun computeLiqBufferPct(mark: BigDecimal, liq: BigDecimal): BigDecimal? {
        if (mark.signum() <= 0) return null
        if (liq.signum() <= 0) return null
        return mark.subtract(liq).abs()
            .divide(mark, 6, RoundingMode.HALF_UP)
    }

    /** PnL estimado se fechasse agora (sem fee de saída). */
    private fun computeEstimatedNetPnl(hedge: HedgeEntry, cex: CexPositionRisk): BigDecimal {
        val funding = hedge.accumulatedFundingFees ?: BigDecimal.ZERO
        val entryFee = hedge.entryCexFeeUsd ?: BigDecimal.ZERO
        return cex.unRealizedProfit.subtract(funding).subtract(entryFee)
    }

    /** Última amostra por hedge para calcular delta/min. */
    private data class LastSample(val ts: Instant, val liqBuffer: BigDecimal)
    private val lastSample = ConcurrentHashMap<UUID, LastSample>()

    private fun computeVelocity(hedgeId: UUID, currentBuffer: BigDecimal?, now: Instant): BigDecimal? {
        if (currentBuffer == null) {
            lastSample.remove(hedgeId)
            return null
        }
        val prev = lastSample.put(hedgeId, LastSample(now, currentBuffer)) ?: return null
        val elapsedMs = Duration.between(prev.ts, now).toMillis()
        if (elapsedMs <= 0) return null
        val minutes = BigDecimal(elapsedMs).divide(BigDecimal(60_000), 8, RoundingMode.HALF_UP)
        if (minutes.signum() == 0) return null
        return currentBuffer.subtract(prev.liqBuffer).divide(minutes, 8, RoundingMode.HALF_UP)
    }

    private fun maybeEmitAlert(
        hedge: HedgeEntry,
        cex: CexPositionRisk,
        liqBuffer: BigDecimal?,
        velocity: BigDecimal?,
        estimatedNetPnl: BigDecimal,
    ) {
        if (liqBuffer == null) return
        val severity = when {
            liqBuffer < criticalThreshold -> "CRITICAL"
            liqBuffer < warnThreshold     -> "WARNING"
            else                          -> return
        }

        val nowMs = System.currentTimeMillis()
        val last = lastAlertMs[hedge.id.value] ?: 0L
        // CRITICAL sempre passa; WARNING respeita throttle.
        if (severity == "WARNING" && (nowMs - last) < alertThrottleMs) return
        lastAlertMs[hedge.id.value] = nowMs

        val bufferPctStr = liqBuffer.multiply(BigDecimal(100)).setScale(2, RoundingMode.HALF_UP)
        val velocityStr = velocity?.multiply(BigDecimal(100))?.setScale(4, RoundingMode.HALF_UP)?.toPlainString()
            ?: "n/a"
        val title = "Proximidade de liquidação $severity: ${cex.exchangeId} ${cex.symbol}"
        val body = buildString {
            append("Hedge: ").append(hedge.pair).append(" (").append(hedge.id.value).append(")\n")
            append("Buffer até liquidação: ").append(bufferPctStr).append("%\n")
            append("Mark: ").append(cex.markPrice.toPlainString())
                .append(" | Liq: ").append(cex.liquidationPrice.toPlainString()).append("\n")
            append("PnL estimado (sem fee saída): $").append(estimatedNetPnl.setScale(4, RoundingMode.HALF_UP)).append("\n")
            append("Velocidade do buffer: ").append(velocityStr).append(" %/min\n")
            append("Leverage: ").append(cex.leverage).append("x | Margin: ").append(cex.marginType)
        }
        alertNotifier.sendOperationalAlert(severity, title, body)
    }

    private fun pruneOldSnapshots(now: Instant) {
        try {
            val threshold = now.minus(Duration.ofDays(retentionDays))
            val deleted = snapshotRepository.deleteOlderThan(threshold)
            if (deleted > 0) log.info("[PERP-MON] Podou {} snapshot(s) antigos (> {}d).", deleted, retentionDays)
        } catch (e: Exception) {
            log.warn("[PERP-MON] Falha ao podar snapshots antigos: {}", e.message)
        }
    }
}
