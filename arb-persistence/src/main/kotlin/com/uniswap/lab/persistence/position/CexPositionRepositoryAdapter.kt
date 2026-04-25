package com.uniswap.lab.persistence.position

import com.uniswap.lab.domain.models.CexPositionRisk
import com.uniswap.lab.domain.trade.CexPositionRepository
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional

@Repository
class CexPositionRepositoryAdapter(
    private val jpa: CexPositionJpaRepository,
) : CexPositionRepository {

    @Transactional
    override fun reconcile(exchangeId: String, positions: List<CexPositionRisk>) {
        val now = System.currentTimeMillis()
        val activeSymbols = positions.map { it.symbol }.toSet()

        // Upsert — saveAll do JPA faz merge por @Id
        val entities = positions.map { pos ->
            CexPositionJpaEntity(
                id               = pos.id,
                exchangeId       = pos.exchangeId,
                symbol           = pos.symbol,
                positionAmt      = pos.positionAmt,
                entryPrice       = pos.entryPrice,
                markPrice        = pos.markPrice,
                liquidationPrice = pos.liquidationPrice,
                unrealizedPnl    = pos.unRealizedProfit,
                leverage         = pos.leverage,
                isolatedMargin   = pos.isolatedMargin,
                marginType       = pos.marginType,
                updateTime       = pos.updateTime,
                lastSyncAt       = now,
                matchedHedgeId   = pos.matchedHedgeId,
            )
        }
        if (entities.isNotEmpty()) jpa.saveAll(entities)

        // Delete de símbolos ausentes — mesma transação do upsert.
        val existing = jpa.findByExchangeId(exchangeId)
        val stale = existing.filter { it.symbol !in activeSymbols }
        if (stale.isNotEmpty()) jpa.deleteAll(stale)
    }

    @Transactional(readOnly = true)
    override fun findAll(): List<CexPositionRisk> =
        jpa.findAll().map { it.toDomain() }

    @Transactional(readOnly = true)
    override fun findByExchange(exchangeId: String): List<CexPositionRisk> =
        jpa.findByExchangeId(exchangeId).map { it.toDomain() }

    private fun CexPositionJpaEntity.toDomain(): CexPositionRisk = CexPositionRisk(
        id               = id,
        exchangeId       = exchangeId,
        symbol           = symbol,
        positionAmt      = positionAmt,
        entryPrice       = entryPrice,
        markPrice        = markPrice,
        liquidationPrice = liquidationPrice,
        unRealizedProfit = unrealizedPnl,
        leverage         = leverage,
        isolatedMargin   = isolatedMargin,
        marginType       = marginType,
        updateTime       = updateTime,
        matchedHedgeId   = matchedHedgeId,
    )
}
