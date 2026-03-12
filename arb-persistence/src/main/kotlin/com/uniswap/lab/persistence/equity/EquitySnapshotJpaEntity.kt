package com.uniswap.lab.persistence.equity

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "equity_snapshots")
class EquitySnapshotJpaEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    val recordedAt: Instant = Instant.now(),

    val trigger: String,

    @Column(precision = 20, scale = 6) val dexUsdc: BigDecimal?,
    @Column(precision = 20, scale = 4) val dexTotalUsd: BigDecimal?,

    @Column(precision = 20, scale = 8) val cexEth: BigDecimal?,
    @Column(precision = 20, scale = 4) val cexUsdt: BigDecimal?,
    @Column(precision = 20, scale = 4) val cexTotalUsd: BigDecimal?,

    @Column(precision = 20, scale = 4) val ethPriceUsd: BigDecimal?,
    @Column(precision = 20, scale = 4) val totalUsd: BigDecimal?,

    /** UUID do trade que originou este snapshot. null = snapshot de STARTUP. */
    val sourceTradeId: UUID? = null,
)
