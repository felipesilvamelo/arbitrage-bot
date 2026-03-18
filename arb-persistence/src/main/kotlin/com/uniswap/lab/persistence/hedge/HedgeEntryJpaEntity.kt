package com.uniswap.lab.persistence.hedge

import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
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
        )
    }
}
