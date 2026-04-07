package com.uniswap.lab.persistence.hedge

import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "hedge_journal")
class HedgeEntryJpaEntity(
    @Id val id: UUID,
    val pair: String,
    @Column(unique = true) val clientOrderId: String,
    val cexOrderId: String?,
    @Enumerated(EnumType.STRING) val direction: TradeDirection,
    @Column(precision = 30, scale = 10) val sizeBase: BigDecimal,
    val filled: Boolean,
    @Column(precision = 30, scale = 10) val filledSize: BigDecimal?,
    @Column(precision = 18, scale = 8)  val avgFillPrice: BigDecimal?,
    val createdAt: Instant,
    val resolvedAt: Instant?,
    @Column(nullable = false) val exchangeId: String = "OKX",
    /** FIX V15: tipo de execução. DEFAULT 'SPOT' retrocompatível. */
    @Column(nullable = false) val tradeType: String = "SPOT",
    /** Máquina de estados. DEFAULT 'OPEN' retrocompatível. V20: expandido para 20 chars (SHADOW_CLOSED=12). */
    @Column(nullable = false, length = 20) val status: String = "OPEN",
    @Column(precision = 18, scale = 8) val accumulatedFundingFees: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitDexPrice: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitCexPrice: BigDecimal? = null,

    // --- Novos campos V18 ---
    @Column(precision = 18, scale = 8) val entryDexPrice: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val entryGasCostUsd: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitGasCostUsd: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val netPnlUsd: BigDecimal? = null,
    // --- Friction Costs V21 ---
    @Column(precision = 18, scale = 8) val entryCexFeeUsd: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitCexFeeUsd: BigDecimal? = null,
) {
    fun toDomain() = HedgeEntry(
        id            = HedgeEntryId(id),
        pair          = pair,
        clientOrderId = clientOrderId,
        cexOrderId    = cexOrderId,
        direction     = direction,
        sizeBase      = sizeBase,
        filled        = filled,
        filledSize    = filledSize,
        avgFillPrice  = avgFillPrice,
        createdAt     = createdAt,
        resolvedAt    = resolvedAt,
        exchangeId    = exchangeId,
        tradeType              = runCatching { CexTradeType.valueOf(tradeType) }
                                     .getOrDefault(CexTradeType.SPOT),
        status                 = runCatching { HedgeStatus.valueOf(status) }
                                     .getOrDefault(HedgeStatus.OPEN),
        accumulatedFundingFees = accumulatedFundingFees,
        exitDexPrice           = exitDexPrice,
        exitCexPrice           = exitCexPrice,
        entryDexPrice          = entryDexPrice,
        entryGasCostUsd        = entryGasCostUsd,
        exitGasCostUsd         = exitGasCostUsd,
        netPnlUsd              = netPnlUsd,
        entryCexFeeUsd         = entryCexFeeUsd,
        exitCexFeeUsd          = exitCexFeeUsd,
    )

    companion object {
        fun fromDomain(e: HedgeEntry) = HedgeEntryJpaEntity(
            id            = e.id.value,
            pair          = e.pair,
            clientOrderId = e.clientOrderId,
            cexOrderId    = e.cexOrderId,
            direction     = e.direction,
            sizeBase      = e.sizeBase,
            filled        = e.filled,
            filledSize    = e.filledSize,
            avgFillPrice  = e.avgFillPrice,
            createdAt     = e.createdAt,
            resolvedAt    = e.resolvedAt,
            exchangeId    = e.exchangeId,
            tradeType              = e.tradeType.name,
            status                 = e.status.name,
            accumulatedFundingFees = e.accumulatedFundingFees,
            exitDexPrice           = e.exitDexPrice,
            exitCexPrice           = e.exitCexPrice,
            entryDexPrice          = e.entryDexPrice,
            entryGasCostUsd        = e.entryGasCostUsd,
            exitGasCostUsd         = e.exitGasCostUsd,
            netPnlUsd              = e.netPnlUsd,
            entryCexFeeUsd         = e.entryCexFeeUsd,
            exitCexFeeUsd          = e.exitCexFeeUsd,
        )
    }
}
