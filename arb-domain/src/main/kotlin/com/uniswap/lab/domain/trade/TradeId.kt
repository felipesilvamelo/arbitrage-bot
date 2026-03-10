package com.uniswap.lab.domain.trade

import java.util.UUID

@JvmInline
value class TradeId(val value: UUID) {
    companion object {
        fun generate() = TradeId(UUID.randomUUID())
    }
}
