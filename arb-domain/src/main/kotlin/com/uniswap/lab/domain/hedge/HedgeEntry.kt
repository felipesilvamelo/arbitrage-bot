package com.uniswap.lab.domain.hedge

import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.time.Instant

data class HedgeEntry(
    val id: HedgeEntryId,
    val pair: String,
    val clientOrderId: String,
    val cexOrderId: String?,
    val direction: TradeDirection,
    val sizeBase: BigDecimal,
    val filled: Boolean,
    val filledSize: BigDecimal?,
    val avgFillPrice: BigDecimal?,
    val createdAt: Instant,
    val resolvedAt: Instant?,
    /** Exchange CEX onde a ordem foi (ou será) executada. Default "OKX" para retrocompatibilidade. */
    val exchangeId: String = "OKX",
) {
    val isPending: Boolean get() = !filled && resolvedAt == null

    fun resolve(
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry = copy(
        cexOrderId   = cexOrderId,
        filled       = true,
        filledSize   = filledSize,
        avgFillPrice = avgFillPrice,
        resolvedAt   = Instant.now(),
    )
}
