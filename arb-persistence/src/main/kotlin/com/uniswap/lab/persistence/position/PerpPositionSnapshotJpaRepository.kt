package com.uniswap.lab.persistence.position

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface PerpPositionSnapshotJpaRepository : JpaRepository<PerpPositionSnapshotJpaEntity, Long> {

    fun findFirstByHedgeIdOrderBySnapshotTsDesc(hedgeId: UUID): PerpPositionSnapshotJpaEntity?

    @Modifying
    @Query("DELETE FROM PerpPositionSnapshotJpaEntity s WHERE s.snapshotTs < :threshold")
    fun deleteOlderThan(@Param("threshold") threshold: Instant): Int
}
