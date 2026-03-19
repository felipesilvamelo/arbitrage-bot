package com.uniswap.lab.persistence.trade

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.trade.Trade
import com.uniswap.lab.domain.trade.TradeId
import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "trade_executions")
class TradeJpaEntity(
    @Id val id: UUID,
    val pair: String,
    @Enumerated(EnumType.STRING) val direction: TradeDirection,
    @Column(precision = 30, scale = 10) val sizeBase: BigDecimal,
    @Column(precision = 18, scale = 4)  val sizeUsd: BigDecimal,
    @Column(precision = 18, scale = 8)  val dexPrice: BigDecimal,
    @Column(precision = 18, scale = 8)  val cexPrice: BigDecimal,
    @Column(precision = 18, scale = 4)  val netProfitUsd: BigDecimal,
    @Column(precision = 18, scale = 4)  val gasCostUsd: BigDecimal,
    @Column(precision = 18, scale = 4)  val cexFeeUsd: BigDecimal,
    @Column(precision = 18, scale = 4)  val poolFeeUsd: BigDecimal,
    val latencyMs: Long,
    val dexTxHash: String?,
    val cexOrderId: String?,
    val success: Boolean,
    val executedAt: Instant,
    /** FIX V15: modalidade SPOT ou PERP. DEFAULT 'SPOT' retrocompatível. */
    @Column(nullable = false) val tradeType: String = "SPOT",
) {
    fun toDomain() = Trade(
        id           = TradeId(id),
        pair         = pair,
        direction    = direction,
        sizeBase     = sizeBase,
        sizeUsd      = sizeUsd,
        dexPrice     = dexPrice,
        cexPrice     = cexPrice,
        netProfitUsd = netProfitUsd,
        gasCostUsd   = gasCostUsd,
        cexFeeUsd    = cexFeeUsd,
        poolFeeUsd   = poolFeeUsd,
        latencyMs    = latencyMs,
        dexTxHash    = dexTxHash,
        cexOrderId   = cexOrderId,
        success      = success,
        executedAt   = executedAt,
        tradeType    = runCatching { CexTradeType.valueOf(tradeType) }
                           .getOrDefault(CexTradeType.SPOT),
    )

    companion object {
        fun fromDomain(t: Trade) = TradeJpaEntity(
            id           = t.id.value,
            pair         = t.pair,
            direction    = t.direction,
            sizeBase     = t.sizeBase,
            sizeUsd      = t.sizeUsd,
            dexPrice     = t.dexPrice,
            cexPrice     = t.cexPrice,
            netProfitUsd = t.netProfitUsd,
            gasCostUsd   = t.gasCostUsd,
            cexFeeUsd    = t.cexFeeUsd,
            poolFeeUsd   = t.poolFeeUsd,
            latencyMs    = t.latencyMs,
            dexTxHash    = t.dexTxHash,
            cexOrderId   = t.cexOrderId,
            success      = t.success,
            executedAt   = t.executedAt,
            tradeType    = t.tradeType.name,
        )
    }
}
