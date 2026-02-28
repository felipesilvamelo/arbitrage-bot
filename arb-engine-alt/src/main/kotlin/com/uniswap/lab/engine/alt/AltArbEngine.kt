package com.uniswap.lab.engine.alt

import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.monitor.CoinbasePriceFeed
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
class AltArbEngine(
    private val inventory: InventoryService,
    private val execution: ExecutionService,
    private val priceFeed: CoinbasePriceFeed,
    private val metrics: ArbitrageMetrics
) {
    private val log = LoggerFactory.getLogger(AltArbEngine::class.java)

    @Scheduled(fixedDelay = 2000)
    fun evaluateAlts() {
        // Lógica para Altcoins (WatchlistMonitor) a 2s
        // Usando o perfil ALT_SNIPER
    }
}
