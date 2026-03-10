package com.uniswap.lab.persistence.hedge

import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import org.springframework.stereotype.Repository
import java.math.BigDecimal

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
}
