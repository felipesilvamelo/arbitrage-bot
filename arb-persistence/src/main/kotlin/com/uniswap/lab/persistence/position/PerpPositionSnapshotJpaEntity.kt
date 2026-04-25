package com.uniswap.lab.persistence.position

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "perp_position_snapshots")
class PerpPositionSnapshotJpaEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "hedge_id", nullable = false)
    var hedgeId: UUID = UUID.randomUUID(),

    @Column(name = "snapshot_ts", nullable = false)
    var snapshotTs: Instant = Instant.now(),

    @Column(name = "exchange_id", nullable = false, length = 32)
    var exchangeId: String = "",

    @Column(name = "symbol", nullable = false, length = 32)
    var symbol: String = "",

    @Column(name = "position_amt", nullable = false, precision = 30, scale = 10)
    var positionAmt: BigDecimal = BigDecimal.ZERO,

    @Column(name = "mark_price", nullable = false, precision = 18, scale = 8)
    var markPrice: BigDecimal = BigDecimal.ZERO,

    @Column(name = "liquidation_price", nullable = false, precision = 18, scale = 8)
    var liquidationPrice: BigDecimal = BigDecimal.ZERO,

    @Column(name = "unrealized_pnl_usd", nullable = false, precision = 18, scale = 8)
    var unrealizedPnlUsd: BigDecimal = BigDecimal.ZERO,

    @Column(name = "leverage", nullable = false)
    var leverage: Int = 1,

    @Column(name = "isolated_margin_usd", nullable = false, precision = 18, scale = 8)
    var isolatedMarginUsd: BigDecimal = BigDecimal.ZERO,

    @Column(name = "liq_buffer_pct", precision = 10, scale = 6)
    var liqBufferPct: BigDecimal? = null,

    @Column(name = "accumulated_funding_usd", precision = 18, scale = 8)
    var accumulatedFundingUsd: BigDecimal? = null,

    @Column(name = "entry_cex_fee_usd", precision = 18, scale = 8)
    var entryCexFeeUsd: BigDecimal? = null,

    @Column(name = "estimated_net_pnl_usd", precision = 18, scale = 8)
    var estimatedNetPnlUsd: BigDecimal? = null,

    @Column(name = "liq_buffer_velocity_pct_min", precision = 12, scale = 8)
    var liqBufferVelocityPctMin: BigDecimal? = null,
)
