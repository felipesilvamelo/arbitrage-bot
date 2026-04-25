package com.uniswap.lab.persistence.pair

import org.springframework.data.jpa.repository.JpaRepository

interface PairCexConfigJpaRepository : JpaRepository<PairCexConfigEntity, Long>
