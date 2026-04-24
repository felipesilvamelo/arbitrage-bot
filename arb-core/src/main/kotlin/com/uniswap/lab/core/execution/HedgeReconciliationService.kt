package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Reconcilia posições de hedge órfãs detectadas no startup.
 *
 * Responsabilidade única: detectar e reverter entradas [HedgeEntry] pendentes
 * persistidas em sessões anteriores que terminaram abruptamente (crash, restart).
 *
 * Chamado por [com.uniswap.lab.core.startup.StartupHealthCheck] antes do início
 * do loop de arbitragem.
 */
@Service
class HedgeReconciliationService(
    private val cex:          CexTradeClient,
    private val cexRegistry:  CexClientRegistry,
    private val cexInventory: CexInventoryService,
    private val hedgeRepo:    HedgeRepository,
    private val pairProps:    PairArbitrageProperties,
    private val alertNotifier: AlertNotifier,
) {
    private val log = LoggerFactory.getLogger(HedgeReconciliationService::class.java)

    companion object {
        private const val CEX_RETRY_COUNT = 3
    }

    /**
     * Verifica se há entradas CEX pendentes persistidas (de uma sessão anterior que crashou)
     * e reverte-as antes de iniciar o loop de arbitragem.
     *
     * @return true se alguma entrada foi encontrada e processada; false caso contrário
     */
    fun reconcileOrphanedEntry(): Boolean {
        val pending = hedgeRepo.findPending()
        if (pending.isEmpty()) return false

        log.warn("[HEDGE] {} HEDGE_ORPHAN(s) detectado(s) no startup", pending.size)

        // Mapa de pairId → pairConfig pré-carregado para evitar N lookups no loop
        val pairConfigMap = pairProps.allConfiguredPairs().associateBy { it.id }

        orphanLoop@ for (entry in pending) {
            // Guard: entry em CLOSING foi reservada pelo ExitEngine antes do restart.
            // Não interferir — o ExitEngine retomará o fechamento após o boot.
            if (entry.isClosing) {
                log.info(
                    "[HEDGE] Órfão {} está em CLOSING — ExitEngineService retomará após startup.",
                    entry.clientOrderId,
                )
                continue@orphanLoop
            }

            log.warn("[HEDGE] Processando órfão: pair={} side={} filled={} clientOrderId={} tradeType={}",
                entry.pair, entry.direction.cexSide, entry.filled,
                entry.clientOrderId, entry.tradeType)

            val pairConfig = pairConfigMap[entry.pair]
            // instId necessário para consultar ordens na OKX por orderId/clientOrderId
            val instId = pairConfig?.cexTradingProductId ?: ""

            val entryCex = cexRegistry.getClient(entry.exchangeId) ?: cex

            if (!entry.filled) {
                // Processo morreu antes/durante placeMarketOrder — consultar CEX por clientOrderId
                val filledOrder = findFilledOrderForEntry(entry, instId, entryCex)
                if (filledOrder == null) {
                    log.info("[HEDGE] Órfão {} — sem fill encontrado no CEX. Removendo.", entry.clientOrderId)
                    hedgeRepo.deleteById(entry.id)
                    continue
                }
                reverseOrphanedOrder(entry, filledOrder, pairConfig, entryCex)
            } else {
                // Processo morreu após fill — consultar CEX por cexOrderId
                val cexOrderId = entry.cexOrderId
                if (cexOrderId == null) {
                    log.warn("[HEDGE] Órfão filled=true sem cexOrderId — removendo.")
                    hedgeRepo.deleteById(entry.id)
                    continue@orphanLoop
                }
                val orderStatus = try {
                    entryCex.getOrder(cexOrderId, instId)
                } catch (e: Exception) {
                    log.error("[HEDGE] Falha ao consultar órfão {} (instId={}): {}", cexOrderId, instId, e.message)
                    hedgeRepo.deleteById(entry.id)
                    continue
                }
                if (orderStatus.status != "FILLED") {
                    log.info("[HEDGE] Órfão {} status={} — nada a reverter.", cexOrderId, orderStatus.status)
                    hedgeRepo.deleteById(entry.id)
                    continue
                }
                reverseOrphanedOrder(entry, CexOrderResult(
                    orderId      = cexOrderId,
                    filled       = true,
                    filledSize   = entry.filledSize ?: entry.sizeBase,
                    filledValue  = BigDecimal.ZERO,
                    avgFillPrice = entry.avgFillPrice ?: BigDecimal.ZERO,
                    fee          = BigDecimal.ZERO,
                ), pairConfig, entryCex)
            }

            hedgeRepo.deleteById(entry.id)
            cexInventory.refreshBalances()
        }
        return true
    }

    // ─── Helpers privados ─────────────────────────────────────────────────────

    private fun findFilledOrderForEntry(entry: HedgeEntry, instId: String, entryCex: CexTradeClient): CexOrderResult? {
        val ids = listOf(entry.clientOrderId) +
            (0 until CEX_RETRY_COUNT).map { "${entry.clientOrderId.take(29)}r$it" }
        return ids.firstNotNullOfOrNull { id ->
            try { entryCex.getOrderByClientId(id, instId) }
            catch (e: Exception) {
                log.warn("[HEDGE] Falha ao consultar clientOrderId={} (instId={}): {}", id, instId, e.message)
                null
            }
        }
    }

    private fun reverseOrphanedOrder(
        entry:       HedgeEntry,
        filledOrder: CexOrderResult,
        pairConfig:  com.uniswap.lab.domain.models.PairConfig?,
        entryCex:    CexTradeClient,
    ) {
        val originalSide = entry.direction.cexSide
        val reverseSide  = if (originalSide == "BUY") "SELL" else "BUY"
        val productId    = pairConfig?.cexTradingProductId ?: entry.pair.replace("/", "-")
        val decimals     = pairConfig?.cexBaseDecimals ?: 6

        alertNotifier.sendTradeNotification(
            side     = "HEDGE_ORPHAN_DETECTED[${entry.pair}/$originalSide]",
            amount   = filledOrder.filledSize.setScale(6, RoundingMode.HALF_UP),
            deltaUsd = BigDecimal.ZERO,
            totalUsd = BigDecimal.ZERO,
            txHash   = "CEX:${filledOrder.orderId}",
        )

        log.warn("[HEDGE] Revertendo órfão: {} {} {} @ aprox {}",
            reverseSide, filledOrder.filledSize.setScale(6, RoundingMode.HALF_UP),
            productId, filledOrder.avgFillPrice.setScale(4, RoundingMode.HALF_UP))

        try {
            val sizeForReverse = filledOrder.filledSize.takeIf { it > BigDecimal.ZERO }
                ?: entry.sizeBase
            val baseSize  = if (reverseSide == "SELL")
                sizeForReverse.setScale(decimals, RoundingMode.DOWN) else null
            val quoteSize = if (reverseSide == "BUY")
                sizeForReverse.multiply(
                    filledOrder.avgFillPrice.takeIf { it > BigDecimal.ZERO } ?: entry.sizeBase
                ).setScale(2, RoundingMode.HALF_UP) else null
            entryCex.placeMarketOrder(
                productId     = productId,
                side          = reverseSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = UUID.randomUUID().toString().replace("-", ""),
                tradeType     = entry.tradeType,  // FIX V15: era SPOT implícito para PERP
            )
            log.info("[HEDGE] Posição órfã revertida com sucesso.")
            alertNotifier.sendTradeNotification(
                side     = "HEDGE_ORPHAN_REVERSED[${entry.pair}/$reverseSide]",
                amount   = sizeForReverse.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:${filledOrder.orderId}",
            )
        } catch (e: Exception) {
            log.error("[HEDGE] CRÍTICO — falha ao reverter órfã: {}", e.message, e)
            alertNotifier.sendTradeNotification(
                side     = "HEDGE_ORPHAN_REVERSE_FAILED[${entry.pair}]",
                amount   = filledOrder.filledSize.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:${filledOrder.orderId}",
            )
        }
    }
}
