package com.uniswap.lab.persistence.position

import org.springframework.data.jpa.repository.JpaRepository

interface CexPositionJpaRepository : JpaRepository<CexPositionJpaEntity, String> {
    fun findByExchangeId(exchangeId: String): List<CexPositionJpaEntity>
}
