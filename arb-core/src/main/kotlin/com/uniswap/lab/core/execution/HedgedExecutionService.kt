package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.rebalance.RebalanceService
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeMetrics
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Coordena o hedge dual-leg: swap DEX + ordem CEX em paralelo.
 *
 * Fluxo:
 *  1. Grava HedgeEntry pendente no banco antes da ordem CEX (recovery em caso de crash)
 *  2. Submete leg DEX em background thread
 *  3. Executa ordem CEX de forma síncrona (~100 ms)
 *  4. Aguarda confirmação DEX (até 30 s)
 *  5. Retry CEX se não preenchida (3× com backoff 100/300/900 ms)
 *  6. Em falha DEX: reverte posição CEX automaticamente
 *  7. Grava trade completo de forma assíncrona via [TradeRecorder] (fire-and-forget)
 *
 * Dependência obrigatória — requer [CexTradeClient] configurado (OKX_API_KEY + OKX_SECRET_KEY no .env).
 */
@Service
class HedgedExecutionService(
    private val dex:          ExecutionService,
    private val cex:          CexTradeClient,
    private val cexInventory: CexInventoryService,
    private val telegram:     TelegramNotifier,
    private val metrics:      ArbitrageMetrics,
    private val hedgeRepo:    HedgeRepository,
    private val rebalance:    RebalanceService,
    private val pairProps:    PairArbitrageProperties,
    @Value("\${arbitrage.eth-usdc.pool-fee:500}")
    private val ethUsdcPoolFee: Int = 500,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double = 0.1,
) {
    private val log = LoggerFactory.getLogger(HedgedExecutionService::class.java)

    @Autowired(required = false)
    private var tradeRecorder: TradeRecorder? = null

    // Pool de threads DEX: uma thread dedicada por par para evitar que múltiplos pares
    // enfileirem na mesma thread e percam janelas de arbitragem pelo timeout de 30s.
    // O cache é lazy: a thread só é criada quando o par executa o primeiro hedge.
    private val dexExecutors = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ExecutorService>()

    private fun dexExecutorFor(pairId: String) = dexExecutors.computeIfAbsent(pairId) {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "hedge-dex-$pairId").also { it.isDaemon = true }
        }
    }

    companion object {
        private val WEI_PER_ETH       = BigDecimal("1e18")
        private val GAS_ESTIMATE      = ExecutionService.GAS_ESTIMATE
        private val HUNDRED           = BigDecimal("100")
        private val CEX_BUY_BUFFER    = BigDecimal("1.01")
        private const val DEX_TIMEOUT_S   = 30L
        private const val CEX_RETRY_COUNT = 3
        private val CEX_RETRY_DELAYS_MS   = longArrayOf(100L, 300L, 900L)
    }

    private val GAS_PRICE: BigInteger by lazy {
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MULTI-PAR: executePairHedgedTrade
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Executa hedge dual-leg para qualquer par configurado.
     *
     * @param pair            Configuração completa do par
     * @param direction       Direção DEX
     * @param amount          Volume em unidades humanas do base token
     * @param dexPrice        Preço DEX fresco validado antes da chamada
     * @param cexPrice        Preço CEX mid para sizing da ordem
     * @param expectedMetrics Métricas pré-calculadas para logging DEX
     */
    fun executePairHedgedTrade(
        pair:            PairConfig,
        direction:       TradeDirection,
        amount:          BigDecimal,
        dexPrice:        BigDecimal,
        cexPrice:        BigDecimal,
        expectedMetrics: TradeMetrics? = null,
    ): HedgeResult {
        val tradeStart    = System.currentTimeMillis()
        val clientOrderId = UUID.randomUUID().toString().replace("-", "")
        val cexSide       = direction.cexSide

        // ── Leg DEX: background — thread dedicada por par para não bloquear outros pares ──
        val dexFuture = dexExecutorFor(pair.id).submit<ExecutionService.PairTradeResult> {
            try {
                dex.executePairTrade(
                    pair            = pair,
                    direction       = direction,
                    amount          = amount,
                    dexPrice        = dexPrice,
                    expectedMetrics = expectedMetrics,
                )
            } catch (e: Exception) {
                log.error("[HEDGE][{}] DEX leg exception: {}", pair.id, e.message, e)
                ExecutionService.PairTradeResult(success = false)
            }
        }

        // ── Persiste entrada pendente ANTES da ordem (filled=false) ───────────
        val pendingEntry = hedgeRepo.save(HedgeEntry(
            id            = HedgeEntryId.generate(),
            pair          = pair.id,
            clientOrderId = clientOrderId,
            cexOrderId    = null,
            direction     = direction,
            sizeBase      = amount,
            filled        = false,
            filledSize    = null,
            avgFillPrice  = null,
            createdAt     = Instant.now(),
            resolvedAt    = null,
        ))

        // ── Leg CEX: síncrono ─────────────────────────────────────────────────
        var cexResult: CexOrderResult? = try {
            val baseSize  = if (cexSide == "SELL")
                amount.setScale(pair.cexBaseDecimals, RoundingMode.DOWN)
            else null
            val quoteSize = if (cexSide == "BUY")
                amount.multiply(cexPrice).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP)
            else null
            cex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = cexSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = clientOrderId,
            )
        } catch (e: Exception) {
            log.warn("[HEDGE][{}] CEX leg falhou na primeira tentativa: {}", pair.id, e.message)
            null
        }

        // ── Aguarda DEX ───────────────────────────────────────────────────────
        val dexTradeResult: ExecutionService.PairTradeResult = try {
            dexFuture.get(DEX_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            log.error("[HEDGE][{}] DEX leg timeout após {} s", pair.id, DEX_TIMEOUT_S)
            ExecutionService.PairTradeResult(success = false)
        } catch (e: ExecutionException) {
            log.error("[HEDGE][{}] DEX leg exception: {}", pair.id, e.cause?.message ?: e.message)
            ExecutionService.PairTradeResult(success = false)
        }
        val dexSuccess = dexTradeResult.success
        val dexTxHash  = dexTradeResult.txHash

        // ── Retry CEX ────────────────────────────────────────────────────────
        if (cexResult == null) {
            cexResult = retryCexOrder(pair, cexSide, amount, cexPrice, clientOrderId)
        }

        // ── Atualiza journal: filled=true após fill confirmado ────────────────
        if (cexResult != null && cexResult.filled) {
            hedgeRepo.markResolved(
                id           = pendingEntry.id,
                cexOrderId   = cexResult.orderId,
                filledSize   = cexResult.filledSize,
                avgFillPrice = cexResult.avgFillPrice,
            )
        }

        // ── Tratamento de falha ───────────────────────────────────────────────
        if (!dexSuccess && cexResult != null && cexResult.filled) {
            reverseCexPosition(pair, cexSide, cexResult.filledSize, cexResult.avgFillPrice)
            hedgeRepo.deleteById(pendingEntry.id)
            telegram.sendTradeNotification(
                side     = "HEDGE_FAIL_DEX_REVERSED[${pair.id}/${direction.label}]",
                amount   = amount.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:${cexResult.orderId}",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            tradeRecorder?.record(
                success      = false,
                dexTxHash    = null,
                cexOrderId   = cexResult.orderId,
                netProfitUsd = BigDecimal.ZERO,
                pair         = pair.id,
                direction    = direction,
                sizeBase     = amount,
                sizeUsd      = amount.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP),
                dexPrice     = dexPrice,
                cexPrice     = cexPrice,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
            )
            return HedgeResult(success = false, cexOrderId = cexResult.orderId)
        }

        if (dexSuccess && (cexResult == null || !cexResult.filled)) {
            val orderId = cexResult?.orderId ?: "N/A"
            log.error("[HEDGE][{}] SPLIT FILL — DEX confirmado, CEX {} não preenchido.", pair.id, orderId)
            telegram.sendTradeNotification(
                side     = "HEDGE_SPLIT_FILL[${pair.id}/${direction.label}]",
                amount   = amount.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:$orderId",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            tradeRecorder?.record(
                success      = false,
                dexTxHash    = null,
                cexOrderId   = orderId.takeIf { it != "N/A" },
                netProfitUsd = BigDecimal.ZERO,
                pair         = pair.id,
                direction    = direction,
                sizeBase     = amount,
                sizeUsd      = amount.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP),
                dexPrice     = dexPrice,
                cexPrice     = cexPrice,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
            )
            return HedgeResult(success = true, cexOrderId = orderId, splitFill = true)
        }

        if (!dexSuccess && (cexResult == null || !cexResult.filled)) {
            log.warn("[HEDGE][{}] Ambas as pernas falharam.", pair.id)
            hedgeRepo.deleteById(pendingEntry.id)
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            tradeRecorder?.record(
                success      = false,
                dexTxHash    = null,
                cexOrderId   = null,
                netProfitUsd = BigDecimal.ZERO,
                pair         = pair.id,
                direction    = direction,
                sizeBase     = amount,
                sizeUsd      = amount.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP),
                dexPrice     = dexPrice,
                cexPrice     = cexPrice,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
            )
            return HedgeResult(success = false)
        }

        // ── Sucesso: ambas as pernas confirmadas ──────────────────────────────
        val cexFillPrice = cexResult!!.avgFillPrice
        val cexFee       = cexResult.fee

        val lockedSpreadPct = dexPrice.subtract(cexFillPrice).abs()
            .divide(cexFillPrice, 8, RoundingMode.HALF_UP)
            .multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)

        val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(GAS_PRICE))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)

        val pairPoolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd     = pairPoolFeePct.multiply(amount.multiply(cexPrice)).setScale(4, RoundingMode.HALF_UP)

        val netProfitUsd: BigDecimal = if (direction == TradeDirection.DEX_SELL) {
            val dexReceivedUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.subtract(pairPoolFeePct)).setScale(4, RoundingMode.HALF_UP)
            val cexPaidUsd = cexResult.filledValue.add(cexResult.fee).setScale(4, RoundingMode.HALF_UP)
            dexReceivedUsd.subtract(cexPaidUsd).subtract(gasCostUsd).setScale(4, RoundingMode.HALF_UP)
        } else {
            val dexPaidUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.add(pairPoolFeePct)).setScale(4, RoundingMode.HALF_UP)
            val cexReceivedUsd = cexResult.filledValue.subtract(cexResult.fee).setScale(4, RoundingMode.HALF_UP)
            cexReceivedUsd.subtract(dexPaidUsd).subtract(gasCostUsd).setScale(4, RoundingMode.HALF_UP)
        }

        metrics.recordHedgeTrade(netProfitUsd, true)
        rebalance.notifyTrade(pair.id)
        hedgeRepo.deleteById(pendingEntry.id)
        cexInventory.refreshBalances()

        log.info(
            "[HEDGE][{}] HEDGE_SUCCESS  side={}  size={}  dex={}  cex={}  spread={}%  net=\${}",
            pair.id, direction.label, amount.setScale(6, RoundingMode.HALF_UP),
            dexPrice.setScale(4, RoundingMode.HALF_UP), cexFillPrice.setScale(4, RoundingMode.HALF_UP),
            lockedSpreadPct, netProfitUsd,
        )

        // Fire-and-forget: grava trade no banco sem impactar latência
        val latencyMs = System.currentTimeMillis() - tradeStart
        val sizeUsd   = amount.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)
        tradeRecorder?.record(
            success      = true,
            dexTxHash    = dexTxHash,
            cexOrderId   = cexResult.orderId,
            netProfitUsd = netProfitUsd,
            pair         = pair.id,
            direction    = direction,
            sizeBase     = amount,
            sizeUsd      = sizeUsd,
            dexPrice     = dexPrice,
            cexPrice     = cexFillPrice,
            gasCostUsd   = gasCostUsd,
            cexFeeUsd    = cexFee,
            poolFeeUsd   = poolFeeUsd,
            latencyMs    = latencyMs,
        )

        return HedgeResult(
            success           = true,
            dexTxHash         = dexTxHash,
            cexOrderId        = cexResult.orderId,
            dexExecutionPrice = dexPrice,
            cexExecutionPrice = cexFillPrice,
            lockedSpreadPct   = lockedSpreadPct,
            netProfitUsd      = netProfitUsd,
        )
    }

    // ─── Reconciliação de hedge órfão (startup) ───────────────────────────────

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
            log.warn("[HEDGE] Processando órfão: pair={} side={} filled={} clientOrderId={}",
                entry.pair, entry.direction.cexSide, entry.filled, entry.clientOrderId)

            val pairConfig = pairConfigMap[entry.pair]
            // instId necessário para consultar ordens na OKX por orderId/clientOrderId
            val instId = pairConfig?.cexTradingProductId ?: ""

            if (!entry.filled) {
                // Processo morreu antes/durante placeMarketOrder — consultar CEX por clientOrderId
                val filledOrder = findFilledOrderForEntry(entry, instId)
                if (filledOrder == null) {
                    log.info("[HEDGE] Órfão {} — sem fill encontrado no CEX. Removendo.", entry.clientOrderId)
                    hedgeRepo.deleteById(entry.id)
                    continue
                }
                reverseOrphanedOrder(entry, filledOrder, pairConfig)
            } else {
                // Processo morreu após fill — consultar CEX por cexOrderId
                val cexOrderId = entry.cexOrderId
                if (cexOrderId == null) {
                    log.warn("[HEDGE] Órfão filled=true sem cexOrderId — removendo.")
                    hedgeRepo.deleteById(entry.id)
                    continue@orphanLoop
                }
                val orderStatus = try {
                    cex.getOrder(cexOrderId, instId)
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
                ), pairConfig)
            }

            hedgeRepo.deleteById(entry.id)
            cexInventory.refreshBalances()
        }
        return true
    }

    // ─── Helpers privados ─────────────────────────────────────────────────────

    private fun retryCexOrder(
        pair:          PairConfig,
        cexSide:       String,
        amount:        BigDecimal,
        cexPrice:      BigDecimal,
        clientOrderId: String,
    ): CexOrderResult? {
        for (i in 0 until CEX_RETRY_COUNT) {
            Thread.sleep(CEX_RETRY_DELAYS_MS[i])
            log.warn("[HEDGE][{}] CEX retry {}/{}", pair.id, i + 1, CEX_RETRY_COUNT)
            try {
                val retryId   = "${clientOrderId.take(29)}r${i}"
                val baseSize  = if (cexSide == "SELL")
                    amount.setScale(pair.cexBaseDecimals, RoundingMode.DOWN) else null
                val quoteSize = if (cexSide == "BUY")
                    amount.multiply(cexPrice).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP) else null
                return cex.placeMarketOrder(pair.cexTradingProductId, cexSide, baseSize, quoteSize, retryId)
            } catch (e: Exception) {
                log.warn("[HEDGE][{}] CEX retry {} falhou: {}", pair.id, i + 1, e.message)
            }
        }
        telegram.sendTradeNotification(
            side     = "HEDGE_CEX_EXHAUSTED[${pair.id}/$cexSide]",
            amount   = amount.setScale(6, RoundingMode.HALF_UP),
            deltaUsd = BigDecimal.ZERO,
            totalUsd = BigDecimal.ZERO,
            txHash   = "N/A",
        )
        return null
    }

    private fun reverseCexPosition(
        pair:            PairConfig,
        originalCexSide: String,
        filledSize:      BigDecimal,
        avgFillPrice:    BigDecimal,
    ) {
        val reverseSide = if (originalCexSide == "BUY") "SELL" else "BUY"
        log.warn("[HEDGE][{}] Revertendo posição CEX — {} {} @ aprox {}",
            pair.id, reverseSide, filledSize.setScale(6, RoundingMode.HALF_UP),
            avgFillPrice.setScale(4, RoundingMode.HALF_UP))
        try {
            val baseSize  = if (reverseSide == "SELL")
                filledSize.setScale(pair.cexBaseDecimals, RoundingMode.DOWN) else null
            val quoteSize = if (reverseSide == "BUY")
                filledSize.multiply(avgFillPrice).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP) else null
            cex.placeMarketOrder(pair.cexTradingProductId, reverseSide, baseSize, quoteSize,
                UUID.randomUUID().toString().replace("-", ""))
            log.info("[HEDGE][{}] Posição CEX revertida com sucesso.", pair.id)
        } catch (e: Exception) {
            log.error("[HEDGE][{}] CRÍTICO — falha ao reverter posição CEX: {}", pair.id, e.message, e)
        }
    }

    private fun findFilledOrderForEntry(entry: HedgeEntry, instId: String): CexOrderResult? {
        val ids = listOf(entry.clientOrderId) +
            (0 until CEX_RETRY_COUNT).map { "${entry.clientOrderId.take(29)}r$it" }
        return ids.firstNotNullOfOrNull { id ->
            try { cex.getOrderByClientId(id, instId) }
            catch (e: Exception) {
                log.warn("[HEDGE] Falha ao consultar clientOrderId={} (instId={}): {}", id, instId, e.message)
                null
            }
        }
    }

    private fun reverseOrphanedOrder(
        entry:       HedgeEntry,
        filledOrder: CexOrderResult,
        pairConfig:  PairConfig?,
    ) {
        val originalSide = entry.direction.cexSide
        val reverseSide  = if (originalSide == "BUY") "SELL" else "BUY"
        val productId    = pairConfig?.cexTradingProductId ?: entry.pair.replace("/", "-")
        val decimals     = pairConfig?.cexBaseDecimals ?: 6

        telegram.sendTradeNotification(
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
                ).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP) else null
            cex.placeMarketOrder(productId, reverseSide, baseSize, quoteSize,
                UUID.randomUUID().toString().replace("-", ""))
            log.info("[HEDGE] Posição órfã revertida com sucesso.")
            telegram.sendTradeNotification(
                side     = "HEDGE_ORPHAN_REVERSED[${entry.pair}/$reverseSide]",
                amount   = sizeForReverse.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:${filledOrder.orderId}",
            )
        } catch (e: Exception) {
            log.error("[HEDGE] CRÍTICO — falha ao reverter órfã: {}", e.message, e)
            telegram.sendTradeNotification(
                side     = "HEDGE_ORPHAN_REVERSE_FAILED[${entry.pair}]",
                amount   = filledOrder.filledSize.setScale(6, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = "CEX:${filledOrder.orderId}",
            )
        }
    }
}
