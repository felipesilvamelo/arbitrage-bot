package com.uniswap.lab.persistence.position

import com.uniswap.lab.domain.models.PerpPositionSnapshot
import com.uniswap.lab.domain.trade.PerpPositionSnapshotRepository
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Repository
class PerpPositionSnapshotRepositoryAdapter(
    private val jpa: PerpPositionSnapshotJpaRepository,
) : PerpPositionSnapshotRepository {

    @Transactional
    override fun save(snapshot: PerpPositionSnapshot): PerpPositionSnapshot {
        val entity = PerpPositionSnapshotJpaEntity(
            id                       = null,
            hedgeId                  = snapshot.hedgeId,
            snapshotTs               = snapshot.snapshotTs,
            exchangeId               = snapshot.exchangeId,
            symbol                   = snapshot.symbol,
            positionAmt              = snapshot.positionAmt,
            markPrice                = snapshot.markPrice,
            liquidationPrice         = snapshot.liquidationPrice,
            unrealizedPnlUsd         = snapshot.unrealizedPnlUsd,
            leverage                 = snapshot.leverage,
            isolatedMarginUsd        = snapshot.isolatedMarginUsd,
            liqBufferPct             = snapshot.liqBufferPct,
            accumulatedFundingUsd    = snapshot.accumulatedFundingUsd,
            entryCexFeeUsd           = snapshot.entryCexFeeUsd,
            estimatedNetPnlUsd       = snapshot.estimatedNetPnlUsd,
            liqBufferVelocityPctMin  = snapshot.liqBufferVelocityPctMin,
        )
        val saved = jpa.save(entity)
        return snapshot.copy(id = saved.id)
    }

    @Transactional(readOnly = true)
    override fun findLastFor(hedgeId: UUID): PerpPositionSnapshot? =
        jpa.findFirstByHedgeIdOrderBySnapshotTsDesc(hedgeId)?.toDomain()

    @Transactional
    override fun deleteOlderThan(threshold: Instant): Int =
        jpa.deleteOlderThan(threshold)

    private fun PerpPositionSnapshotJpaEntity.toDomain(): PerpPositionSnapshot = PerpPositionSnapshot(
        id                       = id,
        hedgeId                  = hedgeId,
        snapshotTs               = snapshotTs,
        exchangeId               = exchangeId,
        symbol                   = symbol,
        positionAmt              = positionAmt,
        markPrice                = markPrice,
        liquidationPrice         = liquidationPrice,
        unrealizedPnlUsd         = unrealizedPnlUsd,
        leverage                 = leverage,
        isolatedMarginUsd        = isolatedMarginUsd,
        liqBufferPct             = liqBufferPct,
        accumulatedFundingUsd    = accumulatedFundingUsd,
        entryCexFeeUsd           = entryCexFeeUsd,
        estimatedNetPnlUsd       = estimatedNetPnlUsd,
        liqBufferVelocityPctMin  = liqBufferVelocityPctMin,
    )
}
