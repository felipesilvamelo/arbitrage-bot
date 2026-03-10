package com.uniswap.lab.persistence.hedge

import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface HedgeEntryJpaRepository : JpaRepository<HedgeEntryJpaEntity, UUID> {
    fun findByFilledFalseAndResolvedAtIsNull(): List<HedgeEntryJpaEntity>
    fun findByClientOrderId(clientOrderId: String): HedgeEntryJpaEntity?
}
