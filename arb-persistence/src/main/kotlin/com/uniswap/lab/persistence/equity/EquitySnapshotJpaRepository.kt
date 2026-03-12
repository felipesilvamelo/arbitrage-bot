package com.uniswap.lab.persistence.equity

import org.springframework.data.jpa.repository.JpaRepository

interface EquitySnapshotJpaRepository : JpaRepository<EquitySnapshotJpaEntity, Long>
