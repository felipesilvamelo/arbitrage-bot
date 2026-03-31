package com.uniswap.lab.persistence.hedge

import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.Instant

@Repository
class HedgeRepositoryAdapter(private val jpa: HedgeEntryJpaRepository) : HedgeRepository {
    override fun save(entry: HedgeEntry)  = jpa.save(HedgeEntryJpaEntity.fromDomain(entry)).toDomain()
    override fun findPending()            = jpa.findByFilledFalseAndResolvedAtIsNull().map { it.toDomain() }
    override fun findByClientOrderId(clientOrderId: String) =
        jpa.findByClientOrderId(clientOrderId)?.toDomain()

    override fun markResolved(
        id: HedgeEntryId,
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry? {
        val entity = jpa.findById(id.value).orElse(null) ?: return null
        val updated = HedgeEntryJpaEntity.fromDomain(
            entity.toDomain().resolve(cexOrderId, filledSize, avgFillPrice)
        )
        return jpa.save(updated).toDomain()
    }

    override fun deleteById(id: HedgeEntryId) = jpa.deleteById(id.value)

    override fun findAllOpen(): List<HedgeEntry> =
        jpa.findByStatusIn(listOf(HedgeStatus.OPEN.name, HedgeStatus.SHADOW_OPEN.name)).map { it.toDomain() }

    override fun findStaleClosing(before: Instant): List<HedgeEntry> =
        jpa.findByStatusAndCreatedAtBefore(HedgeStatus.CLOSING.name, before).map { it.toDomain() }

    override fun compareAndSetClosing(id: HedgeEntryId): Boolean =
        jpa.compareAndSetClosing(id.value) == 1

    override fun markClosed(
        id:             HedgeEntryId,
        exitDexPrice:   BigDecimal,
        exitCexPrice:   BigDecimal,
        exitGasCostUsd: BigDecimal?,
        netPnlUsd:      BigDecimal?,
    ): HedgeEntry? {
        val entry = jpa.findById(id.value).orElse(null)?.toDomain() ?: return null
        val targetStatus = if (entry.status == HedgeStatus.SHADOW_OPEN) HedgeStatus.SHADOW_CLOSED else HedgeStatus.CLOSED
        
        jpa.markClosed(
            id             = id.value,
            status         = targetStatus.name,
            exitDexPrice   = exitDexPrice,
            exitCexPrice   = exitCexPrice,
            exitGasCostUsd = exitGasCostUsd,
            netPnlUsd      = netPnlUsd
        )
        return jpa.findById(id.value).orElse(null)?.toDomain()
    }

    override fun addFundingFee(id: HedgeEntryId, fee: BigDecimal): BigDecimal? {
        val updated = jpa.addFundingFee(id.value, fee)
        if (updated == 0) return null
        return jpa.findById(id.value).orElse(null)?.accumulatedFundingFees
    }

    override fun findAllOrphan(): List<HedgeEntry> =
        jpa.findByStatus(HedgeStatus.ORPHAN.name).map { it.toDomain() }
}
