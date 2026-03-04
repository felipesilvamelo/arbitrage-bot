package com.uniswap.lab.core.engine

import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.core.exchange.CoinbaseTradeClient
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramService
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeMetrics
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class HedgeResult(
    val success: Boolean,
    val dexTxHash: String?       = null,
    val cexOrderId: String?      = null,
    val dexExecutionPrice: BigDecimal = BigDecimal.ZERO,
    val cexExecutionPrice: BigDecimal = BigDecimal.ZERO,
    val lockedSpreadPct: BigDecimal   = BigDecimal.ZERO,
    val netProfitUsd: BigDecimal      = BigDecimal.ZERO,
    val splitFill: Boolean            = false,
)

/**
 * Coordinates dual-leg arbitrage: DEX swap + CEX hedge in parallel.
 *
 * Execution flow:
 *  1. Submit DEX leg to background thread (returns immediately)
 *  2. Execute CEX market order synchronously (~100 ms)
 *  3. Await DEX confirmation (up to 30 s)
 *  4. Retry CEX if not filled (3× with 100/300/900 ms backoff)
 *  5. On DEX failure: reverse CEX order and alert Telegram
 *  6. Calculate and return [HedgeResult] with locked spread + real net profit
 *
 * Dependência obrigatória — requer [CoinbaseTradeClient] configurado (COINBASE_KEY_ID + COINBASE_PRIVATE_KEY no .env).
 */
@Service
class HedgedExecutionService(
    private val dex: ExecutionService,
    private val cex: CoinbaseTradeClient,
    private val cexInventory: CexInventoryService,
    private val telegram: TelegramService,
    private val metrics: ArbitrageMetrics,
    @Value("\${arbitrage.eth-usdc.pool-fee:500}")
    private val ethUsdcPoolFee: Int = 500,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double = 0.1,
) {
    private val log = LoggerFactory.getLogger(HedgedExecutionService::class.java)

    // Single-thread executor for DEX leg — trades are already gated by EthArbEngine cooldown
    private val dexExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hedge-dex-leg").also { it.isDaemon = true }
    }

    companion object {
        private val WEI_PER_ETH  = BigDecimal("1e18")
        private val GAS_LIMIT    = BigInteger.valueOf(200_000L)
        private val HUNDRED      = BigDecimal("100")

        // CEX quote size buffer: BUY uses USD amount, slight over-estimate to ensure fill
        private val CEX_BUY_BUFFER = BigDecimal("1.01")

        private const val DEX_TIMEOUT_S   = 30L
        private const val CEX_RETRY_COUNT = 3
        private val CEX_RETRY_DELAYS_MS   = longArrayOf(100L, 300L, 900L)
    }

    // gas price em wei (lido do YAML via @Value, avaliado na primeira chamada)
    private val GAS_PRICE: BigInteger by lazy {
        BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()
    }

    /**
     * Executes a hedged trade (both DEX and CEX legs simultaneously).
     *
     * @param direction         Direção DEX — [TradeDirection.DEX_SELL] (vende ETH no DEX, compra na CEX)
     *                          ou [TradeDirection.DEX_BUY] (compra ETH no DEX, vende na CEX).
     * @param amount            Trade size in ETH
     * @param dexPrice          Fresh DEX price (USDC/ETH) validated just before call
     * @param cexPrice          Current CEX mid price for sizing
     * @param preTradeSnapshot  Pre-trade DEX wallet snapshot (passed through to ExecutionService)
     * @param expectedMetrics   Pre-computed P&L metrics for DEX telemetry logging
     */
    fun executeHedgedTrade(
        direction: TradeDirection,
        amount: BigDecimal,
        dexPrice: BigDecimal,
        cexPrice: BigDecimal,
        preTradeSnapshot: InventorySnapshot?,
        expectedMetrics: TradeMetrics?,
    ): HedgeResult {
        val clientOrderId = UUID.randomUUID().toString()
        val cexSide       = direction.cexSide

        // ── Leg DEX: dispatched to background thread ──────────────────────────
        val dexFuture = dexExecutor.submit<Boolean> {
            try {
                dex.executeTrade(
                    direction        = direction,
                    amount           = amount,
                    dexPrice         = dexPrice,
                    preTradeSnapshot = preTradeSnapshot,
                    expectedMetrics  = expectedMetrics,
                )
            } catch (e: Exception) {
                log.error("[HEDGE] DEX leg threw exception: {}", e.message, e)
                false
            }
        }

        // ── Leg CEX: synchronous (market orders fill in < 200 ms) ─────────────
        var cexResult = try {
            val baseSize  = if (cexSide == "SELL") amount else null
            val quoteSize = if (cexSide == "BUY")
                amount.multiply(cexPrice).multiply(CEX_BUY_BUFFER)
                    .setScale(2, RoundingMode.HALF_UP)
            else null

            cex.placeMarketOrder(
                productId     = "ETH-USDC",
                side          = cexSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = clientOrderId,
            )
        } catch (e: Exception) {
            log.warn("[HEDGE] CEX leg failed on first attempt: {}", e.message)
            null
        }

        // ── Await DEX confirmation ────────────────────────────────────────────
        val dexSuccess: Boolean = try {
            dexFuture.get(DEX_TIMEOUT_S, TimeUnit.SECONDS) == true
        } catch (e: TimeoutException) {
            log.error("[HEDGE] DEX leg timed out after {} s", DEX_TIMEOUT_S)
            false
        } catch (e: ExecutionException) {
            log.error("[HEDGE] DEX leg execution exception: {}", e.cause?.message ?: e.message)
            false
        }

        // ── CEX retry if initial placement failed ─────────────────────────────
        if (cexResult == null) {
            cexResult = retryCexOrderEth(cexSide, amount, cexPrice, clientOrderId)
        }

        // ── Failure handling ──────────────────────────────────────────────────
        if (!dexSuccess && cexResult != null && cexResult.filled) {
            // DEX failed — reverse CEX to restore flat inventory
            reverseCexPositionEth(cexSide, cexResult.filledSize, cexResult.avgFillPrice)
            telegram.sendTradeNotification(
                side      = "HEDGE_FAIL_DEX_REVERSED[${direction.label}]",
                amount    = amount.setScale(6, RoundingMode.HALF_UP),
                deltaEth  = BigDecimal.ZERO,
                totalEth  = BigDecimal.ZERO,
                txHash    = "CEX:${cexResult.orderId}",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            return HedgeResult(success = false, cexOrderId = cexResult.orderId)
        }

        if (dexSuccess && (cexResult == null || !cexResult.filled)) {
            // DEX confirmed but CEX empty — unhedged inventory exposure
            val orderId = cexResult?.orderId ?: "N/A"
            log.error(
                "[HEDGE] SPLIT FILL — DEX confirmed but CEX order {} not filled. " +
                "Manual review required.", orderId
            )
            telegram.sendTradeNotification(
                side     = "HEDGE_SPLIT_FILL[${direction.label}]",
                amount   = amount.setScale(6, RoundingMode.HALF_UP),
                deltaEth = BigDecimal.ZERO,
                totalEth = BigDecimal.ZERO,
                txHash   = "CEX:$orderId",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            return HedgeResult(
                success    = true,
                cexOrderId = orderId,
                splitFill  = true,
            )
        }

        if (!dexSuccess && (cexResult == null || !cexResult.filled)) {
            log.warn("[HEDGE] Both legs failed — no position opened.")
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            return HedgeResult(success = false)
        }

        // ── Both legs confirmed ───────────────────────────────────────────────
        val cexFillPrice = cexResult!!.avgFillPrice
        val cexFee       = cexResult.fee

        // Locked spread: absolute price difference / cex price
        val lockedSpreadPct = dexPrice.subtract(cexFillPrice).abs()
            .divide(cexFillPrice, 8, RoundingMode.HALF_UP)
            .multiply(HUNDRED)
            .setScale(4, RoundingMode.HALF_UP)

        // Net profit: depends on direction
        val gasCostUsd = BigDecimal(GAS_LIMIT.multiply(GAS_PRICE))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice)
            .setScale(4, RoundingMode.HALF_UP)

        val ethUsdcPoolFeePct = BigDecimal(ethUsdcPoolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val netProfitUsd: BigDecimal = if (direction == TradeDirection.DEX_SELL) {
            // SELL DEX: receive dexPrice × amount × (1-poolFee)
            // BUY  CEX: pay cexFillValue + cexFee
            val dexReceivedUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.subtract(ethUsdcPoolFeePct))
                .setScale(4, RoundingMode.HALF_UP)
            val cexPaidUsd = cexResult.filledValue.add(cexFee)
                .setScale(4, RoundingMode.HALF_UP)
            dexReceivedUsd.subtract(cexPaidUsd).subtract(gasCostUsd)
                .setScale(4, RoundingMode.HALF_UP)
        } else {
            // BUY DEX: pay dexPrice × amount × (1+poolFee)
            // SELL CEX: receive cexFillValue - cexFee
            val dexPaidUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.add(ethUsdcPoolFeePct))
                .setScale(4, RoundingMode.HALF_UP)
            val cexReceivedUsd = cexResult.filledValue.subtract(cexFee)
                .setScale(4, RoundingMode.HALF_UP)
            cexReceivedUsd.subtract(dexPaidUsd).subtract(gasCostUsd)
                .setScale(4, RoundingMode.HALF_UP)
        }

        metrics.recordHedgeTrade(netProfitUsd, true)

        log.info(
            "[HEDGE] HEDGE_SUCCESS  side={}  size={} ETH  dexPrice={}  cexFill={}  " +
            "lockedSpread={}%  cexFee={}  net=\${}",
            direction.label,
            amount.setScale(6, RoundingMode.HALF_UP),
            dexPrice.setScale(2, RoundingMode.HALF_UP),
            cexFillPrice.setScale(2, RoundingMode.HALF_UP),
            lockedSpreadPct,
            cexFee.setScale(4, RoundingMode.HALF_UP),
            netProfitUsd,
        )

        cexInventory.refreshBalances()

        return HedgeResult(
            success            = true,
            cexOrderId         = cexResult.orderId,
            dexExecutionPrice  = dexPrice,
            cexExecutionPrice  = cexFillPrice,
            lockedSpreadPct    = lockedSpreadPct,
            netProfitUsd       = netProfitUsd,
        )
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // MULTI-PAIR: versão pair-aware de executeHedgedTrade
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Executa hedge dual-leg para qualquer par configurado.
     *
     * Fluxo idêntico ao [executeHedgedTrade], mas usa [PairConfig] para:
     *  - Roteamento do produto CEX correto (ex: "LINK-USDC")
     *  - Logging com identificação do par
     *  - Cálculo de lucro com decimais corretos
     *
     * @param pair       Configuração completa do par
     * @param direction  Direção DEX
     * @param amount     Volume em unidades humanas do base token
     * @param dexPrice   Preço DEX fresco (quote/base)
     * @param cexPrice   Preço CEX mid para sizing da ordem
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
        val clientOrderId = UUID.randomUUID().toString()
        val cexSide       = direction.cexSide

        // ── Leg DEX: background ───────────────────────────────────────────────
        val dexFuture = dexExecutor.submit<Boolean> {
            try {
                dex.executePairTrade(
                    pair             = pair,
                    direction        = direction,
                    amount           = amount,
                    dexPrice         = dexPrice,
                    expectedMetrics  = expectedMetrics,
                ).success
            } catch (e: Exception) {
                log.error("[HEDGE][{}] DEX leg exception: {}", pair.id, e.message, e)
                false
            }
        }

        // ── Leg CEX: síncrono ─────────────────────────────────────────────────
        var cexResult = try {
            val baseSize  = if (cexSide == "SELL") amount else null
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
        val dexSuccess: Boolean = try {
            dexFuture.get(DEX_TIMEOUT_S, TimeUnit.SECONDS) == true
        } catch (e: TimeoutException) {
            log.error("[HEDGE][{}] DEX leg timeout após {} s", pair.id, DEX_TIMEOUT_S)
            false
        } catch (e: ExecutionException) {
            log.error("[HEDGE][{}] DEX leg execution exception: {}", pair.id, e.cause?.message ?: e.message)
            false
        }

        // ── Retry CEX ────────────────────────────────────────────────────────
        if (cexResult == null) {
            cexResult = retryCexOrder(pair, cexSide, amount, cexPrice, clientOrderId)
        }

        // ── Tratamento de falha ───────────────────────────────────────────────
        if (!dexSuccess && cexResult != null && cexResult.filled) {
            reverseCexPosition(pair, cexSide, cexResult.filledSize, cexResult.avgFillPrice)
            telegram.sendTradeNotification(
                side     = "HEDGE_FAIL_DEX_REVERSED[${pair.id}/${direction.label}]",
                amount   = amount.setScale(6, RoundingMode.HALF_UP),
                deltaEth = BigDecimal.ZERO,
                totalEth = BigDecimal.ZERO,
                txHash   = "CEX:${cexResult.orderId}",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            return HedgeResult(success = false, cexOrderId = cexResult.orderId)
        }

        if (dexSuccess && (cexResult == null || !cexResult.filled)) {
            val orderId = cexResult?.orderId ?: "N/A"
            log.error("[HEDGE][{}] SPLIT FILL — DEX confirmado, CEX {} não preenchido.", pair.id, orderId)
            telegram.sendTradeNotification(
                side     = "HEDGE_SPLIT_FILL[${pair.id}/${direction.label}]",
                amount   = amount.setScale(6, RoundingMode.HALF_UP),
                deltaEth = BigDecimal.ZERO,
                totalEth = BigDecimal.ZERO,
                txHash   = "CEX:$orderId",
            )
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            cexInventory.refreshBalances()
            return HedgeResult(success = true, cexOrderId = orderId, splitFill = true)
        }

        if (!dexSuccess && (cexResult == null || !cexResult.filled)) {
            log.warn("[HEDGE][{}] Ambas as pernas falharam.", pair.id)
            metrics.recordHedgeTrade(BigDecimal.ZERO, false)
            return HedgeResult(success = false)
        }

        // ── Sucesso: ambas as pernas confirmadas ──────────────────────────────
        val cexFillPrice = cexResult!!.avgFillPrice
        val cexFee       = cexResult.fee

        val lockedSpreadPct = dexPrice.subtract(cexFillPrice).abs()
            .divide(cexFillPrice, 8, RoundingMode.HALF_UP)
            .multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)

        val gasCostUsd = BigDecimal(GAS_LIMIT.multiply(GAS_PRICE))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)

        val pairPoolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val netProfitUsd: BigDecimal = if (direction == TradeDirection.DEX_SELL) {
            val dexReceivedUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.subtract(pairPoolFeePct)).setScale(4, RoundingMode.HALF_UP)
            val cexPaidUsd = cexResult.filledValue.add(cexFee).setScale(4, RoundingMode.HALF_UP)
            dexReceivedUsd.subtract(cexPaidUsd).subtract(gasCostUsd).setScale(4, RoundingMode.HALF_UP)
        } else {
            val dexPaidUsd = amount.multiply(dexPrice)
                .multiply(BigDecimal.ONE.add(pairPoolFeePct)).setScale(4, RoundingMode.HALF_UP)
            val cexReceivedUsd = cexResult.filledValue.subtract(cexFee).setScale(4, RoundingMode.HALF_UP)
            cexReceivedUsd.subtract(dexPaidUsd).subtract(gasCostUsd).setScale(4, RoundingMode.HALF_UP)
        }

        metrics.recordHedgeTrade(netProfitUsd, true)
        log.info(
            "[HEDGE][{}] HEDGE_SUCCESS  side={}  size={}  dex={}  cex={}  spread={}%  net=\${}",
            pair.id, direction.label, amount.setScale(6, RoundingMode.HALF_UP),
            dexPrice.setScale(4, RoundingMode.HALF_UP), cexFillPrice.setScale(4, RoundingMode.HALF_UP),
            lockedSpreadPct, netProfitUsd,
        )

        cexInventory.refreshBalances()

        return HedgeResult(
            success            = true,
            cexOrderId         = cexResult.orderId,
            dexExecutionPrice  = dexPrice,
            cexExecutionPrice  = cexFillPrice,
            lockedSpreadPct    = lockedSpreadPct,
            netProfitUsd       = netProfitUsd,
        )
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /** Versão pair-aware de [retryCexOrder]. */
    private fun retryCexOrder(
        pair: PairConfig,
        cexSide: String,
        amount: BigDecimal,
        cexPrice: BigDecimal,
        clientOrderId: String,
    ): com.uniswap.lab.core.exchange.CexOrderResult? {
        for (i in 0 until CEX_RETRY_COUNT) {
            Thread.sleep(CEX_RETRY_DELAYS_MS[i])
            log.warn("[HEDGE][{}] CEX retry {}/{}", pair.id, i + 1, CEX_RETRY_COUNT)
            try {
                val retryOrderId = "$clientOrderId-retry$i"
                val baseSize  = if (cexSide == "SELL") amount else null
                val quoteSize = if (cexSide == "BUY")
                    amount.multiply(cexPrice).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP)
                else null
                return cex.placeMarketOrder(
                    productId     = pair.cexTradingProductId,
                    side          = cexSide,
                    baseSize      = baseSize,
                    quoteSize     = quoteSize,
                    clientOrderId = retryOrderId,
                )
            } catch (e: Exception) {
                log.warn("[HEDGE][{}] CEX retry {} falhou: {}", pair.id, i + 1, e.message)
            }
        }
        telegram.sendTradeNotification(
            side     = "HEDGE_CEX_EXHAUSTED[${pair.id}/$cexSide]",
            amount   = amount.setScale(6, RoundingMode.HALF_UP),
            deltaEth = BigDecimal.ZERO,
            totalEth = BigDecimal.ZERO,
            txHash   = "N/A",
        )
        return null
    }

    /** Versão pair-aware de [reverseCexPosition]. */
    private fun reverseCexPosition(
        pair: PairConfig,
        originalCexSide: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ) {
        val reverseSide = if (originalCexSide == "BUY") "SELL" else "BUY"
        log.warn("[HEDGE][{}] Revertendo posição CEX — {} {} @ aprox {}",
            pair.id, reverseSide, filledSize.setScale(6, RoundingMode.HALF_UP),
            avgFillPrice.setScale(4, RoundingMode.HALF_UP))
        try {
            val baseSize  = if (reverseSide == "SELL") filledSize else null
            val quoteSize = if (reverseSide == "BUY")
                filledSize.multiply(avgFillPrice).multiply(CEX_BUY_BUFFER).setScale(2, RoundingMode.HALF_UP)
            else null
            cex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = reverseSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = UUID.randomUUID().toString(),
            )
            log.info("[HEDGE][{}] Posição CEX revertida com sucesso.", pair.id)
        } catch (e: Exception) {
            log.error("[HEDGE][{}] CRÍTICO — falha ao reverter posição CEX: {}", pair.id, e.message, e)
        }
    }

    /** Retry exclusivo para o par ETH/USDC (product id hardcoded = "ETH-USDC"). */
    private fun retryCexOrderEth(
        cexSide: String,
        amount: BigDecimal,
        cexPrice: BigDecimal,
        clientOrderId: String,
    ): com.uniswap.lab.core.exchange.CexOrderResult? {
        for (i in 0 until CEX_RETRY_COUNT) {
            Thread.sleep(CEX_RETRY_DELAYS_MS[i])
            log.warn("[HEDGE] CEX retry {}/{} (clientOrderId={})", i + 1, CEX_RETRY_COUNT, clientOrderId)
            try {
                val retryOrderId = "$clientOrderId-retry$i"
                val baseSize  = if (cexSide == "SELL") amount else null
                val quoteSize = if (cexSide == "BUY")
                    amount.multiply(cexPrice).multiply(CEX_BUY_BUFFER)
                        .setScale(2, RoundingMode.HALF_UP)
                else null
                return cex.placeMarketOrder(
                    productId     = "ETH-USDC",
                    side          = cexSide,
                    baseSize      = baseSize,
                    quoteSize     = quoteSize,
                    clientOrderId = retryOrderId,
                )
            } catch (e: Exception) {
                log.warn("[HEDGE] CEX retry {} failed: {}", i + 1, e.message)
            }
        }
        telegram.sendTradeNotification(
            side     = "HEDGE_CEX_EXHAUSTED[$cexSide]",
            amount   = amount.setScale(6, RoundingMode.HALF_UP),
            deltaEth = BigDecimal.ZERO,
            totalEth = BigDecimal.ZERO,
            txHash   = "N/A",
        )
        return null
    }

    /** Reversão exclusiva para o par ETH/USDC (product id hardcoded = "ETH-USDC"). */
    private fun reverseCexPositionEth(
        originalCexSide: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ) {
        val reverseSide = if (originalCexSide == "BUY") "SELL" else "BUY"
        log.warn(
            "[HEDGE] Reversing CEX position — {} {} ETH @ approx {}",
            reverseSide, filledSize.setScale(6, RoundingMode.HALF_UP),
            avgFillPrice.setScale(2, RoundingMode.HALF_UP),
        )
        try {
            val baseSize  = if (reverseSide == "SELL") filledSize else null
            val quoteSize = if (reverseSide == "BUY")
                filledSize.multiply(avgFillPrice).multiply(CEX_BUY_BUFFER)
                    .setScale(2, RoundingMode.HALF_UP)
            else null
            cex.placeMarketOrder(
                productId     = "ETH-USDC",
                side          = reverseSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = UUID.randomUUID().toString(),
            )
            log.info("[HEDGE] CEX position successfully reversed.")
        } catch (e: Exception) {
            log.error("[HEDGE] CRITICAL — failed to reverse CEX position: {}", e.message, e)
        }
    }
}
