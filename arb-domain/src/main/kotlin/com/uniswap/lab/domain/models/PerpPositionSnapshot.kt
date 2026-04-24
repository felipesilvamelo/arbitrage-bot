package com.uniswap.lab.domain.models

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Snapshot histórico append-only de uma posição PERP em aberto.
 *
 * Camada 2 da auditoria delta-neutra: trilha temporal que permite reconstruir
 * a curva de proximidade de liquidação, funding acumulado e PnL estimado ao
 * longo do tempo. Alimentada pelo `PerpPositionMonitoringService` a cada N
 * segundos (default 15s).
 *
 * Campos opcionais (`null`) refletem dados ainda não disponíveis — por
 * exemplo, velocidade do buffer de liquidação só aparece a partir da segunda
 * amostra coletada para o mesmo hedge.
 */
data class PerpPositionSnapshot(
    val id: Long? = null,
    val hedgeId: UUID,
    val snapshotTs: Instant,
    val exchangeId: String,
    val symbol: String,
    val positionAmt: BigDecimal,
    val markPrice: BigDecimal,
    val liquidationPrice: BigDecimal,
    val unrealizedPnlUsd: BigDecimal,
    val leverage: Int,
    val isolatedMarginUsd: BigDecimal,
    val liqBufferPct: BigDecimal?,
    val accumulatedFundingUsd: BigDecimal?,
    val entryCexFeeUsd: BigDecimal?,
    val estimatedNetPnlUsd: BigDecimal?,
    val liqBufferVelocityPctMin: BigDecimal?,
)
