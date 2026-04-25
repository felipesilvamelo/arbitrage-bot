package com.uniswap.lab.persistence.position

import jakarta.persistence.*
import java.math.BigDecimal

@Entity
@Table(name = "cex_open_positions")
class CexPositionJpaEntity(
    @Id
    val id: String,

    val exchangeId: String,

    var symbol: String,

    @Column(precision = 30, scale = 10)
    var positionAmt: BigDecimal,

    @Column(precision = 18, scale = 8)
    var entryPrice: BigDecimal,

    @Column(precision = 18, scale = 8)
    var markPrice: BigDecimal,

    @Column(precision = 18, scale = 8)
    var liquidationPrice: BigDecimal,

    @Column(precision = 18, scale = 8)
    var unrealizedPnl: BigDecimal,

    var leverage: Int,

    @Column(precision = 18, scale = 8)
    var isolatedMargin: BigDecimal,

    var marginType: String,

    var updateTime: Long,
    
    var lastSyncAt: Long,

    @Column(length = 36)
    var matchedHedgeId: String? = null
)
