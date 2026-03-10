package com.uniswap.lab.persistence.trade

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal
import java.util.UUID

interface TradeJpaRepository : JpaRepository<TradeJpaEntity, UUID> {
    fun findTop50ByOrderByExecutedAtDesc(): List<TradeJpaEntity>
    fun countBySuccessTrue(): Long
    @Query("SELECT COALESCE(SUM(t.netProfitUsd), 0) FROM TradeJpaEntity t WHERE t.success = true")
    fun sumNetProfit(): BigDecimal
}
