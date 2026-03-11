package com.uniswap.lab.persistence

import org.springframework.boot.autoconfigure.domain.EntityScan
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.config.EnableJpaRepositories

@Configuration
@EnableJpaRepositories(basePackages = ["com.uniswap.lab.persistence"])
@EntityScan(basePackages = ["com.uniswap.lab.persistence"])
class PersistenceConfig
