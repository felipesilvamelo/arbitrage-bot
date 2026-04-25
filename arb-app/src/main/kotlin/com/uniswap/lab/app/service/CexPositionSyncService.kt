package com.uniswap.lab.app.service

import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.CexPositionRisk
import com.uniswap.lab.domain.trade.CexPositionRepository
import com.uniswap.lab.domain.trade.CexSymbolResolver
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * Camada 1 do monitoramento de posições PERP: sincroniza o estado que a exchange
 * reporta (`/fapi/v2/positionRisk`, `/api/v5/account/positions`) para a tabela
 * `cex_open_positions`. O `PerpPositionMonitoringService` lê esta tabela para
 * gerar snapshots históricos e derivados.
 *
 * Circuit breaker anti-wipe:
 *   Se o cliente retornar lista vazia E existirem hedges abertos para aquela
 *   exchange no journal local, NÃO reconcilia (que esvaziaria a tabela).
 *   Tratamos como suspeita de falha transitória (rate-limit, key rotation,
 *   clock skew) — mantém o último estado conhecido e loga WARN.
 *
 * Hot-path safety: rodando em @Scheduled, NUNCA chamado pelo ArbEngine.
 */
@Service
@ConditionalOnProperty(name = ["arbitrage.cex-position-sync.enabled"], havingValue = "true")
class CexPositionSyncService(
    private val tradeClients: List<CexTradeClient>,
    private val positionRepository: CexPositionRepository,
    private val hedgeRepository: HedgeRepository,
    private val symbolResolver: CexSymbolResolver,
) {
    private val log = LoggerFactory.getLogger(CexPositionSyncService::class.java)

    @Scheduled(fixedDelayString = "\${arbitrage.cex-position-sync.interval-ms:5000}")
    fun syncOpenPositions() {
        val openHedges = try {
            hedgeRepository.findAllOpen()
        } catch (e: Exception) {
            log.warn("[CEX-SYNC] Falha ao listar hedges abertos: {}", e.message)
            return
        }

        for (client in tradeClients) {
            val exchangeId = client.exchangeId()
            try {
                val openPositions = client.fetchOpenPositions()
                val openHedgesForExchange = openHedges.count { it.exchangeId == exchangeId && !it.isShadow }

                // Circuit breaker anti-wipe: vazio + journal tem hedges abertos =
                // suspeita de falha transitória — skip reconcile para não apagar tabela.
                if (openPositions.isEmpty() && openHedgesForExchange > 0) {
                    log.warn(
                        "[CEX-SYNC][{}] Retornou 0 posições mas journal tem {} hedge(s) aberto(s) — " +
                            "pulando reconcile (suspeita de falha transitória)",
                        exchangeId, openHedgesForExchange,
                    )
                    continue
                }

                val enriched = openPositions.map { it.enrichWithHedgeId(openHedges) }
                positionRepository.reconcile(exchangeId, enriched)

                if (log.isDebugEnabled) {
                    log.debug(
                        "[CEX-SYNC][{}] Reconciliou {} posição(ões); hedges abertos locais: {}",
                        exchangeId, enriched.size, openHedgesForExchange,
                    )
                }
            } catch (e: Exception) {
                log.error("[CEX-SYNC][{}] Falha ao sincronizar posições: {}", exchangeId, e.message, e)
            }
        }
    }

    /**
     * Enriquecimento determinístico: casa posição CEX com hedge local via
     * [CexSymbolResolver] (lookup em `pair_cex_configs.product_id`).
     *
     * 1) Resolve `(exchangeId, symbol) → pairId` na fonte de verdade configurada.
     * 2) Se houver pairId, casa pelo `hedge.pair == pairId && hedge.exchangeId == exchangeId`.
     * 3) Fallback de normalização textual permanece para hedges legados que
     *    eventualmente não tenham entrada em `pair_cex_configs` (ex: ambiente
     *    de teste); resolve quote assets idênticos (USDT↔USDT).
     */
    private fun CexPositionRisk.enrichWithHedgeId(openHedges: List<HedgeEntry>): CexPositionRisk {
        val realHedges = openHedges.filter { !it.isShadow }
        val resolvedPairId = symbolResolver.resolvePairId(exchangeId, symbol)
        if (resolvedPairId != null) {
            val matched = realHedges.firstOrNull { hedge ->
                hedge.exchangeId == exchangeId && hedge.pair == resolvedPairId
            }
            if (matched != null) return copy(matchedHedgeId = matched.id.value.toString())
        }

        val normalized = symbol
            .replace("-SWAP", "")
            .replace("-", "")
            .replace("/", "")
            .uppercase()
        val matched = realHedges.firstOrNull { hedge ->
            val hNorm = hedge.pair.replace("-", "").replace("/", "").uppercase()
            hedge.exchangeId == exchangeId && hNorm == normalized
        }
        return copy(matchedHedgeId = matched?.id?.value?.toString())
    }
}
