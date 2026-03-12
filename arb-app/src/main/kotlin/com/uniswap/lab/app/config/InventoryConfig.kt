package com.uniswap.lab.app.config

import com.uniswap.lab.core.inventory.SharedUsdcReserve
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Define beans de inventário compartilhado sem dependências cíclicas.
 *
 * [SharedUsdcReserve] é separado de [PairEngineConfig] porque este config injeta
 * [com.uniswap.lab.core.execution.HedgedExecutionService] no construtor, e
 * [HedgedExecutionService] usa @Autowired(required=false) para [SharedUsdcReserve] —
 * o que criaria um ciclo se o bean fosse definido dentro do próprio [PairEngineConfig].
 */
@Configuration
class InventoryConfig {

    @Bean
    fun sharedUsdcReserve(): SharedUsdcReserve = SharedUsdcReserve()
}
