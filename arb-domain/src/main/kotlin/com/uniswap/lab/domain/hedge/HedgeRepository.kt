package com.uniswap.lab.domain.hedge

import java.math.BigDecimal

interface HedgeRepository {
    fun save(entry: HedgeEntry): HedgeEntry
    fun findPending(): List<HedgeEntry>
    fun findByClientOrderId(clientOrderId: String): HedgeEntry?
    fun markResolved(
        id: HedgeEntryId,
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry?
    fun deleteById(id: HedgeEntryId)
}
