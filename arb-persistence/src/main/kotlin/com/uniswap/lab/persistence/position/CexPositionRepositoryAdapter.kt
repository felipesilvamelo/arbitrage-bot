package com.uniswap.lab.persistence.position

import com.uniswap.lab.domain.models.CexPositionRisk
import com.uniswap.lab.domain.trade.CexPositionRepository
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional

@Repository
class CexPositionRepositoryAdapter(
    private val jpa: CexPositionJpaRepository
) : CexPositionRepository {

    @Transactional
    override fun saveAll(positions: List<CexPositionRisk>) {
        val now = System.currentTimeMillis()
        val entities = positions.map { pos ->
            CexPositionJpaEntity(
                id = pos.id,
                exchangeId = pos.exchangeId,
                symbol = pos.symbol,
                positionAmt = pos.positionAmt,
                entryPrice = pos.entryPrice,
                markPrice = pos.markPrice,
                liquidationPrice = pos.liquidationPrice,
                unrealizedPnl = pos.unRealizedProfit,
                leverage = pos.leverage,
                isolatedMargin = pos.isolatedMargin,
                marginType = pos.marginType,
                updateTime = pos.updateTime,
                lastSyncAt = now,
                matchedHedgeId = pos.matchedHedgeId
            )
        }
        jpa.saveAll(entities)
    }

    @Transactional
    override fun deleteMissingSymbols(exchangeId: String, activeSymbols: List<String>) {
        val allSaved = jpa.findByExchangeId(exchangeId)
        val toDelete = allSaved.filter { it.symbol !in activeSymbols }
        if (toDelete.isNotEmpty()) {
            jpa.deleteAll(toDelete)
        }
    }
}
