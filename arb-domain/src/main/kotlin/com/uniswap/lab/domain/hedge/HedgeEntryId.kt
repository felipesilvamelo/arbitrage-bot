package com.uniswap.lab.domain.hedge

import java.util.UUID

@JvmInline
value class HedgeEntryId(val value: UUID) {
    companion object {
        fun generate() = HedgeEntryId(UUID.randomUUID())
    }
}
