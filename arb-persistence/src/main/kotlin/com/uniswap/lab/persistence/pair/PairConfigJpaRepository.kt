package com.uniswap.lab.persistence.pair

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

interface PairConfigJpaRepository : JpaRepository<PairConfigJpaEntity, String> {

    @Modifying
    @Transactional
    @Query("UPDATE PairConfigJpaEntity p SET p.selfArbThresholdPct = :threshold WHERE p.id = :pairId")
    fun updateSelfArbThreshold(
        @Param("pairId") pairId: String,
        @Param("threshold") threshold: BigDecimal,
    )

    @Modifying
    @Transactional
    @Query("UPDATE PairConfigJpaEntity p SET p.priceImpactEstPct = :value WHERE p.id = :pairId")
    fun updatePriceImpactEstPct(
        @Param("pairId") pairId: String,
        @Param("value") value: BigDecimal,
    )

    @Modifying
    @Transactional
    @Query("UPDATE PairConfigJpaEntity p SET p.cexBalanceBufferPct = :value WHERE p.id = :pairId")
    fun updateCexBalanceBuffer(
        @Param("pairId") pairId: String,
        @Param("value") value: BigDecimal,
    )
}
