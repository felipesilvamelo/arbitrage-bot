package com.uniswap.lab.app.service

import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.trade.CexPositionRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["arbitrage.cex-position-sync.enabled"], havingValue = "true")
class CexPositionSyncService(
    private val tradeClients: List<CexTradeClient>,
    private val positionRepository: CexPositionRepository,
    private val hedgeRepository: HedgeRepository
) {
    private val log = LoggerFactory.getLogger(CexPositionSyncService::class.java)

    @Scheduled(fixedDelay = 5000)
    fun syncOpenPositions() {
        try {
            val openHedges = hedgeRepository.findAllOpen()

            for (client in tradeClients) {
                val openPositions = client.fetchOpenPositions()
                val exchangeId = client.exchangeId()

                if (openPositions.isNotEmpty()) {
                    val enrichedPositions = openPositions.map { pos ->
                        val pairWithoutSwap = pos.symbol.replace("-SWAP", "")
                        
                        val matchedHedge = openHedges.find {
                            it.pair.replace("/", "").replace("-", "") == pairWithoutSwap.replace("/", "").replace("-", "")
                        }
                        
                        pos.matchedHedgeId = matchedHedge?.id?.value?.toString()
                        pos
                    }

                    positionRepository.saveAll(enrichedPositions)
                }
                
                val symbolsInCex = openPositions.map { it.symbol }
                positionRepository.deleteMissingSymbols(exchangeId, symbolsInCex)
            }
        } catch (e: Exception) {
            log.error("[CEX-SYNC] Falha ao sincronizar posições: {}", e.message, e)
        }
    }
}
