package com.uniswap.lab.persistence.trade

import com.uniswap.lab.domain.trade.Trade
import com.uniswap.lab.domain.trade.TradeId
import com.uniswap.lab.domain.trade.TradeRepository
import org.springframework.stereotype.Repository
import java.math.BigDecimal

@Repository
class TradeRepositoryAdapter(private val jpa: TradeJpaRepository) : TradeRepository {
    override fun save(trade: Trade)      = jpa.save(TradeJpaEntity.fromDomain(trade)).toDomain()
    override fun findById(id: TradeId)   = jpa.findById(id.value).map { it.toDomain() }.orElse(null)
    override fun findRecent(limit: Int)  = jpa.findTop50ByOrderByExecutedAtDesc().map { it.toDomain() }
    override fun countSuccessful()       = jpa.countBySuccessTrue()
    override fun sumNetProfit()          = jpa.sumNetProfit()
}
