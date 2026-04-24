package com.uniswap.lab.domain.trade

import com.uniswap.lab.domain.models.PerpPositionSnapshot
import java.time.Instant
import java.util.UUID

/**
 * Porta de persistência para trilha temporal de posições PERP (camada 2).
 *
 * Append-only — inserts apenas. Consultas são sempre por hedge + ordenação
 * temporal descendente.
 */
interface PerpPositionSnapshotRepository {
    fun save(snapshot: PerpPositionSnapshot): PerpPositionSnapshot
    fun findLastFor(hedgeId: UUID): PerpPositionSnapshot?
    fun deleteOlderThan(threshold: Instant): Int
}
