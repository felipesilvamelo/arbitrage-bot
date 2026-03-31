package com.uniswap.lab.persistence.hedge

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

interface HedgeEntryJpaRepository : JpaRepository<HedgeEntryJpaEntity, UUID> {
    fun findByFilledFalseAndResolvedAtIsNull(): List<HedgeEntryJpaEntity>
    fun findByClientOrderId(clientOrderId: String): HedgeEntryJpaEntity?

    /** Busca posições por status. Usa índice parcial em status='OPEN'. */
    fun findByStatus(status: String): List<HedgeEntryJpaEntity>

    /** Busca por múltiplos status (ex: OPEN + SHADOW_OPEN). */
    fun findByStatusIn(statuses: Collection<String>): List<HedgeEntryJpaEntity>

    /**
     * Busca posições em CLOSING com createdAt anterior a [before].
     * Usadas pelo ExitEngineService para recuperar CLOSING travados (stale timeout).
     */
    fun findByStatusAndCreatedAtBefore(status: String, before: Instant): List<HedgeEntryJpaEntity>

    /**
     * CAS atômico OPEN → CLOSING.
     * WHERE status = 'OPEN' garante que apenas um worker consegue a transição.
     * @return 1 se ocorreu, 0 se já estava CLOSING/CLOSED
     */
    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.status = 'CLOSING'
        WHERE h.id = :id AND h.status = 'OPEN'
    """)
    fun compareAndSetClosing(@Param("id") id: UUID): Int

    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.status = :status,
            h.exitDexPrice = :exitDexPrice,
            h.exitCexPrice = :exitCexPrice,
            h.exitGasCostUsd = :exitGasCostUsd,
            h.netPnlUsd = :netPnlUsd,
            h.resolvedAt = CURRENT_TIMESTAMP
        WHERE h.id = :id
          AND h.status NOT IN ('CLOSED', 'SHADOW_CLOSED')
    """)
    fun markClosed(
        @Param("id") id: UUID,
        @Param("status") status: String,
        @Param("exitDexPrice") exitDexPrice: BigDecimal,
        @Param("exitCexPrice") exitCexPrice: BigDecimal,
        @Param("exitGasCostUsd") exitGasCostUsd: BigDecimal?,
        @Param("netPnlUsd") netPnlUsd: BigDecimal?,
    )

    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.accumulatedFundingFees = COALESCE(h.accumulatedFundingFees, 0) + :fee
        WHERE h.id = :id AND h.status = 'OPEN'
    """)
    fun addFundingFee(@Param("id") id: UUID, @Param("fee") fee: BigDecimal): Int
}
