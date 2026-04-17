package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.core.event.TradeResultEvent
import com.uniswap.lab.core.event.TradeStatus
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.domain.dex.DexSwapResult
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeMetrics
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import jakarta.annotation.PostConstruct
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordena o hedge dual-leg: swap DEX (bloqueante) + ordem CEX sequencial.
 *
 * Fluxo sequencial determinístico:
 *  1. Persiste HedgeEntry pendente no banco (crash recovery)
 *  2. Executa leg DEX de forma síncrona e aguarda confirmação on-chain
 *  3. Se DEX falhou: deleta HedgeEntry, retorna sem chamar CEX
 *  4. Se DEX ok: executa CEX com amount exato confirmado
 *  5. Retry CEX se não preenchida (3× com backoff 100/300/900 ms)
 *  6. Atualiza HedgeEntry como resolved na CEX
 *
 * A arquitetura sequencial elimina legging risk: a CEX só é chamada
 * após confirmação on-chain da DEX, e nunca é revertida em caso de falha DEX.
 *
 * Ao final de cada ciclo publica um [TradeResultEvent] via [ApplicationEventPublisher],
 * liberando o hot-path imediatamente. Métricas, Telegram, rebalanceamento e
 * persistência são processados de forma assíncrona por ouvintes Spring.
 *
 * Dependência obrigatória — requer ao menos um [CexTradeClient] configurado via [CexClientRegistry].
 */
@Service
class HedgedExecutionService(
    private val dex:         ExecutionService,
    private val cex:         CexTradeClient,
    private val hedgeRepo:   HedgeRepository,
    private val priceFeed:   PriceFeed,
    private val publisher:   ApplicationEventPublisher,
    private val gasPriceOracle: com.uniswap.lab.core.blockchain.GasPriceOracle,
    /**
     * ObjectProvider quebra a dependência circular PairEngineConfig ↔ HedgedExecutionService
     * sem exigir que CexClientRegistry seja open (CGLIB) — a resolução ocorre na primeira chamada.
     */
    private val cexRegistryProvider: ObjectProvider<com.uniswap.lab.cex.CexClientRegistry>,
    /** Registry de adapters DEX — roteia execução por protocolo (V4, V3, etc.). */
    private val dexRegistry: DexAdapterRegistry,
    /** Provedor de taxa taker por exchange — usado para contabilizar corretagem CEX no P&L. */
    private val cexFeeProvider: CexFeeProvider,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double = 0.1,
    /** Estratégia de saída maker (Post-Only) com order-chasing. Nullable para compatibilidade. */
    private val makerExitStrategy: com.uniswap.lab.core.exit.MakerExitStrategy? = null,
) {
    private val log = LoggerFactory.getLogger(HedgedExecutionService::class.java)

    /** Resolve o CexClientRegistry de forma lazy — o bean é criado em PairEngineConfig após este serviço. */
    private val cexRegistry: com.uniswap.lab.cex.CexClientRegistry get() = cexRegistryProvider.getObject()

    /**
     * Registra uma entrada "fantasma" no banco de dados para simulação do Shadow Mode.
     * Permite que o ExitEngine acompanhe o P&L da entrada até a reversão.
     */
    fun recordShadowEntry(
        pair:              PairConfig,
        direction:         TradeDirection,
        amount:            BigDecimal,
        dexPrice:          BigDecimal,
        expectedFillPrice: BigDecimal,
        expectedMetrics:   TradeMetrics,
        tradeType:         CexTradeType,
        exchangeId:        String
    ): HedgeEntry {
        // Estima corretagem CEX de entrada para contabilidade do Shadow Mode
        val takerFeeRate     = cexFeeProvider.getTakerFeeRate(exchangeId)
        val notionalUsd      = amount.multiply(expectedFillPrice).setScale(4, RoundingMode.HALF_UP)
        val estEntryCexFeeUsd = takerFeeRate.multiply(notionalUsd).setScale(4, RoundingMode.HALF_UP)

        val entry = HedgeEntry(
            id            = HedgeEntryId.generate(),
            pair          = pair.id,
            clientOrderId = "SHD_" + UUID.randomUUID().toString().replace("-", "").take(20),
            cexOrderId    = "SHADOW_ORDER",
            direction     = direction,
            sizeBase      = amount,
            filled        = true,
            filledSize    = amount,
            avgFillPrice  = expectedFillPrice,
            createdAt     = Instant.now(),
            resolvedAt    = Instant.now(),
            exchangeId    = exchangeId,
            tradeType     = tradeType,
            status        = HedgeStatus.SHADOW_OPEN,
            entryDexPrice   = dexPrice,
            entryGasCostUsd = expectedMetrics.gasCostUsd
                .takeIf { it.isNotBlank() }
                ?.let { raw ->
                    raw.toBigDecimalOrNull()
                        ?: run { log.warn("[SHADOW-ENTRY] gasCostUsd inválido: '{}' — registrando null.", raw); null }
                },
            entryCexFeeUsd  = estEntryCexFeeUsd,
        )
        val saved = hedgeRepo.save(entry)
        if (tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP) {
            openShadowPerpPositions.incrementAndGet()
        }
        log.info("[SHADOW-ENTRY][{}] Posição fantasma persistida para acompanhamento: id={} entryCexFeeUsd=\${}",
            pair.id, saved.id.value, estEntryCexFeeUsd)
        return saved
    }

    /**
     * Contador em memória de posições PERP abertas (execução real).
     * Inicializado no startup via [initPerpCounter] a partir do banco.
     * Incrementado ao confirmar fill PERP; decrementado ao fechar posição PERP.
     * Exposto via [openPerpCount] para guard no ArbEngine (sem I/O no hot-path).
     */
    private val openPerpPositions = AtomicInteger(0)

    /**
     * Contador em memória de posições PERP shadow (paper trading).
     * Incrementado em [recordShadowEntry] para PERP; decrementado ao fechar posição shadow.
     * O limite de posições simultâneas aplica-se tanto a posições reais quanto shadow —
     * é um limite estrutural de risco, não de capital.
     */
    private val openShadowPerpPositions = AtomicInteger(0)

    @PostConstruct
    fun initPerpCounter() {
        val allOpen = hedgeRepo.findAllOpen()
        // Contador de posições PERP reais
        val realCount = allOpen
            .count { it.tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP && !it.isShadow }
        openPerpPositions.set(realCount)
        if (realCount > 0) log.info("[HEDGE] {} posição(ões) PERP abertas restauradas no contador.", realCount)
        // Contador de posições PERP shadow
        val shadowCount = allOpen
            .count { it.tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP && it.isShadow }
        openShadowPerpPositions.set(shadowCount)
        if (shadowCount > 0) log.info("[HEDGE] {} posição(ões) PERP shadow restauradas no contador.", shadowCount)
    }

    /** Retorna o número de posições PERP reais abertas (sem acesso a BD — O(1)). */
    fun openPerpCount(): Int = openPerpPositions.get()

    /** Retorna o número de posições PERP shadow abertas (sem acesso a BD — O(1)). */
    fun openShadowPerpCount(): Int = openShadowPerpPositions.get()

    /** Decrementa o contador in-memory de posições PERP shadow. Chamado pelo ExitEngineService no fechamento simulado. */
    fun decrementShadowPerpCount() {
        openShadowPerpPositions.updateAndGet { maxOf(0, it - 1) }
    }

    companion object {
        private val WEI_PER_ETH           = BigDecimal("1e18")
        private val GAS_ESTIMATE          = ExecutionService.GAS_ESTIMATE
        private val HUNDRED               = BigDecimal("100")
        private const val CEX_RETRY_COUNT = 3
        private val CEX_RETRY_DELAYS_MS   = longArrayOf(100L, 300L, 900L)
        /** Threshold padrão de self-arb quando o par não define selfArbThresholdPct. */
        val DEFAULT_SELF_ARB_THRESHOLD    = BigDecimal("0.005")
        /** Slippage tolerance para CEX limit IOC (0.5% = 50bps). */
        private val CEX_SLIPPAGE_PCT      = BigDecimal("0.005")
    }

    /** Gas price dinâmico via EIP-1559 oracle, fallback para config YAML. */
    private fun currentGasPriceWei(): BigInteger {
        return try {
            gasPriceOracle.fetchEip1559Params().effectiveGasPriceWei
        } catch (e: Exception) {
            log.debug("[HEDGE] GasPriceOracle fallback — usando config YAML: {}", e.message)
            BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000")).toBigInteger()
        }
    }

    /** Flag de shutdown — impede novas execuções durante drain de posições. */
    @Volatile private var _shuttingDown = false

    /** Sinaliza início do shutdown. Novas execuções serão rejeitadas. */
    fun beginShutdown() { _shuttingDown = true }

    /** Verifica se o serviço está em processo de shutdown. */
    fun isShuttingDown(): Boolean = _shuttingDown

    // ─────────────────────────────────────────────────────────────────────────
    // MULTI-PAR: executePairHedgedTrade — fluxo sequencial
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Executa hedge dual-leg para qualquer par configurado.
     *
     * @param pair              Configuração completa do par
     * @param direction         Direção DEX
     * @param amount            Volume em unidades humanas do base token
     * @param dexPrice          Preço DEX fresco validado antes da chamada
     * @param cexAsk            Melhor ask atual do book da CEX
     * @param cexBid            Melhor bid atual do book da CEX
     * @param expectedFillPrice VWAP estimado pré-trade (para sizing da ordem BUY)
     * @param expectedMetrics   Métricas pré-calculadas para logging DEX
     */
    fun executePairHedgedTrade(
        pair:              PairConfig,
        direction:         TradeDirection,
        amount:            BigDecimal,
        dexPrice:          BigDecimal,
        cexAsk:            BigDecimal,
        cexBid:            BigDecimal,
        expectedFillPrice: BigDecimal,
        expectedMetrics:   TradeMetrics? = null,
        /**
         * CEX client a usar neste trade, sobrepondo o cliente padrão injetado.
         * null = usa [cex] (exchange padrão injetada pelo Spring). Passado pelo
         * [com.uniswap.lab.engine.ArbEngine] quando o Smart Order Router seleciona
         * uma exchange específica (OKX, Binance, etc.).
         */
        cexOverride:       CexTradeClient? = null,
        /**
         * Modelo de execução CEX: [CexTradeType.SPOT] (default) ou [CexTradeType.PERP].
         * PERP roteia para API de derivativos da exchange selecionada.
         */
        tradeType:         CexTradeType    = CexTradeType.SPOT,
        /**
         * sqrtPriceX96 pré-carregado do WebSocket DEX feed.
         * Quando fornecido, [ExecutionService.executePairTrade] evita o eth_call de getSlot0
         * por trade. Passado pelo [com.uniswap.lab.engine.BaseArbEngine] quando disponível.
         */
        preloadedSqrtPrice: BigInteger? = null,
    ): HedgeResult {
        val activeCex = cexOverride ?: cex
        val tradeStart    = System.currentTimeMillis()
        val clientOrderId = UUID.randomUUID().toString().replace("-", "")
        val cexSide       = direction.cexSide
        val cexMidPrice   = cexAsk.add(cexBid).divide(BigDecimal.TWO, 8, RoundingMode.HALF_UP)

        // Passo 1: Persiste HedgeEntry pendente ANTES da execução (crash recovery)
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
            exchangeId    = activeCex.exchangeId(),
            tradeType     = tradeType,
            status        = HedgeStatus.OPEN,
            entryDexPrice   = dexPrice,
            entryGasCostUsd = runCatching { BigDecimal(expectedMetrics?.gasCostUsd) }.getOrNull(),
        ))

        // Passo 2+3: Executa DEX de forma síncrona e aguarda confirmação on-chain.
        // Timeout protegido no nível do OkHttp (callTimeout=45s no BlockchainConfig)
        // + receipt polling com 15 tentativas × 2s = 30s max.
        val dexStart  = System.currentTimeMillis()
        val dexResult: DexSwapResult = try {
            executeDexLeg(pair, direction, amount, dexPrice, expectedMetrics, preloadedSqrtPrice)
        } catch (e: Exception) {
            log.error("[HEDGE][{}] DEX leg exception: {}", pair.id, e.message, e)
            hedgeRepo.deleteById(pendingEntry.id)
            publisher.publishEvent(TradeResultEvent(
                status       = TradeStatus.FAILED,
                pairId       = pair.id,
                direction    = direction,
                dexTxHash    = null,
                cexOrderId   = null,
                sizeBase     = amount,
                sizeUsd      = BigDecimal.ZERO,
                dexPrice     = dexPrice,
                cexPrice     = BigDecimal.ZERO,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                netProfitUsd = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
                dexLatencyMs = System.currentTimeMillis() - dexStart,
            ))
            return HedgeResult(success = false)
        }
        val dexLatencyMs = System.currentTimeMillis() - dexStart

        // Passo 4: DEX falhou — NÃO entra na CEX
        if (!dexResult.success) {
            // GUARD: Se txHash existe mas receipt timeout (tx enviada ao mempool mas sem confirmação),
            // a tx pode eventualmente ser minerada com sucesso. Neste caso, deletar o HedgeEntry
            // criaria uma posição DEX on-chain sem rastreabilidade nem hedge.
            // Marca como ORPHAN para alerta do operador + reconciliação manual via txHash.
            if (dexResult.txHash != null) {
                log.error(
                    "[HEDGE][{}] DEX RECEIPT TIMEOUT — tx={} enviada mas sem recibo após polling. " +
                    "Tx pode ter sido minerada com sucesso. HedgeEntry mantido como ORPHAN " +
                    "para reconciliação manual. NÃO chamar CEX (estado on-chain incerto).",
                    pair.id, dexResult.txHash,
                )
                hedgeRepo.save(pendingEntry.copy(status = com.uniswap.lab.domain.hedge.HedgeStatus.ORPHAN))
            } else {
                log.warn("[HEDGE][{}] DEX falhou ({}). CEX não executada.",
                    pair.id, dexResult.revertReason)
                hedgeRepo.deleteById(pendingEntry.id)
            }
            publisher.publishEvent(TradeResultEvent(
                status       = TradeStatus.FAILED,
                pairId       = pair.id,
                direction    = direction,
                dexTxHash    = dexResult.txHash,
                cexOrderId   = null,
                sizeBase     = amount,
                sizeUsd      = BigDecimal.ZERO,
                dexPrice     = dexPrice,
                cexPrice     = BigDecimal.ZERO,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                netProfitUsd = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
                dexLatencyMs = dexLatencyMs,
            ))
            return HedgeResult(success = false, dexTxHash = dexResult.txHash)
        }

        val dexTxHash = dexResult.txHash

        // Passo 5: DEX ok — usa output real capturado do swap on-chain.
        // Para DEX_BUY (exactIn de USDC): actualOutputAmount = tokens base realmente recebidos
        // após taxa da pool e slippage — pode diferir do amount planejado.
        // Para DEX_SELL (exactIn de base token): actualOutputAmount = amount (exactIn garante).
        // Fallback em amount para robustez (ex: falha de RPC pós-confirmação).
        val confirmedAmount = dexResult.actualOutputAmount ?: amount

        // Passo 6: Executa CEX com amount exato
        val cexStart: Long = System.currentTimeMillis()
        var cexResult: CexOrderResult? = try {
            val baseSize  = if (cexSide == "SELL")
                confirmedAmount.setScale(pair.cexBaseDecimals, RoundingMode.DOWN)
            else null
            val quoteSize = if (cexSide == "BUY")
                confirmedAmount.multiply(expectedFillPrice).setScale(2, RoundingMode.HALF_UP)
            else null
            // Price limit para slippage protection: BUY com margem acima, SELL com margem abaixo
            val priceLimit = if (cexSide == "BUY")
                expectedFillPrice.multiply(BigDecimal.ONE.add(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
            else
                expectedFillPrice.multiply(BigDecimal.ONE.subtract(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
            activeCex.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = cexSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = clientOrderId,
                tradeType     = tradeType,
                priceLimit    = priceLimit,
            )
        } catch (e: Exception) {
            log.warn("[HEDGE][{}] CEX leg falhou na primeira tentativa: {}", pair.id, e.message)
            null
        }

        // Retry CEX se não preenchida na primeira tentativa
        if (cexResult == null) {
            cexResult = executeCexWithRetry(pair, cexSide, confirmedAmount, expectedFillPrice, clientOrderId, activeCex, tradeType)
        }
        val cexLatencyMs = System.currentTimeMillis() - cexStart

        // Atualiza journal: filled=true após fill confirmado
        if (cexResult != null && cexResult.filled) {
            // fee OKX já está em quote currency (USDC) — usar diretamente como USD.
            // Fallback via taker rate × notional quando API retorna zero.
            val entryCexFeeUsd = cexResult.fee
                .setScale(4, RoundingMode.HALF_UP)
                .takeIf { it > BigDecimal.ZERO }
                ?: cexFeeProvider.getTakerFeeRate(activeCex.exchangeId())
                    .multiply(cexResult.filledSize.multiply(cexResult.avgFillPrice))
                    .setScale(4, RoundingMode.HALF_UP)

            val entryWithFee = hedgeRepo.markResolved(
                id           = pendingEntry.id,
                cexOrderId   = cexResult.orderId,
                filledSize   = cexResult.filledSize,
                avgFillPrice = cexResult.avgFillPrice,
            )?.copy(entryCexFeeUsd = entryCexFeeUsd)
            if (entryWithFee != null) hedgeRepo.save(entryWithFee)

            // Incrementa contador PERP ao confirmar fill — sem I/O, O(1)
            if (tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP) {
                openPerpPositions.incrementAndGet()
            }
        }

        // ── Split fill: DEX confirmado, CEX esgotou todos os retries sem fill ────
        // Marca a posição como ORPHAN: leg DEX está on-chain mas sem hedge na CEX.
        // ExitEngine ignora entradas ORPHAN; requer intervenção manual do operador.
        if (cexResult == null || !cexResult.filled) {
            val orderId = cexResult?.orderId ?: "N/A"
            log.error(
                "[HEDGE][{}] SPLIT FILL → ORPHAN — DEX tx={} confirmado on-chain, " +
                "CEX {} esgotou retries sem fill. Posição marcada ORPHAN — intervenção manual necessária.",
                pair.id, dexTxHash, orderId,
            )
            // Persiste ORPHAN para rastreabilidade e alerta de reconciliação
            hedgeRepo.save(pendingEntry.copy(status = com.uniswap.lab.domain.hedge.HedgeStatus.ORPHAN))
            publisher.publishEvent(TradeResultEvent(
                status       = TradeStatus.SPLIT_FILL,
                pairId       = pair.id,
                direction    = direction,
                dexTxHash    = dexTxHash,
                cexOrderId   = orderId.takeIf { it != "N/A" },
                sizeBase     = confirmedAmount,
                sizeUsd      = confirmedAmount.multiply(cexMidPrice).setScale(4, RoundingMode.HALF_UP),
                dexPrice     = dexPrice,
                cexPrice     = cexMidPrice,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                netProfitUsd = BigDecimal.ZERO,
                latencyMs    = System.currentTimeMillis() - tradeStart,
                cexExhausted = (cexResult == null),
                dexLatencyMs = dexLatencyMs,
                cexLatencyMs = cexLatencyMs,
            ))
            return HedgeResult(success = true, dexTxHash = dexTxHash, cexOrderId = orderId, splitFill = true)
        }

        // ── Sucesso: ambas as pernas confirmadas ──────────────────────────────
        val cexFillPrice = cexResult.avgFillPrice
        val cexFee       = cexResult.fee

        val lockedSpreadPct = dexPrice.subtract(cexFillPrice).abs()
            .divide(cexFillPrice, 8, RoundingMode.HALF_UP)
            .multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)

        // Gas é pago em ETH na Base L2 — usar preço ETH, não preço do token base
        val ethPriceUsd = if (pair.baseIsNativeEth) cexMidPrice
            else priceFeed.getLatestPriceFor("ETH-USDT") ?: cexMidPrice
        val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(currentGasPriceWei()))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(ethPriceUsd).setScale(4, RoundingMode.HALF_UP)

        val pairPoolFeePct = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)

        // FIX: pool fee calculado explicitamente e subtraído do netProfitUsd.
        // Antes, pairPoolFeePct era multiplicado diretamente no dexReceivedUsd/dexPaidUsd,
        // fazendo com que o poolFeeUsd reportado no evento fosse uma duplicação do custo
        // já embutido no netProfitUsd — inconsistência no breakdown financeiro.
        // Agora: netProfitUsd = spread_bruto - poolFeeUsd - gasCostUsd - cexFeeUsd,
        // onde cada custo é contabilizado exatamente uma vez.
        val netProfitUsd: BigDecimal
        val poolFeeUsd: BigDecimal

        if (direction == TradeDirection.DEX_SELL) {
            // DEX_SELL: exactIn de base tokens. confirmedAmount = input (base).
            // Receita DEX bruta = input * dexPrice (antes da taxa de pool).
            // Taxa de pool = pairPoolFeePct * dexReceivedGross.
            val dexReceivedGross = confirmedAmount.multiply(dexPrice).setScale(4, RoundingMode.HALF_UP)
            poolFeeUsd           = pairPoolFeePct.multiply(dexReceivedGross).setScale(4, RoundingMode.HALF_UP)
            val cexPaidUsd       = cexResult.filledValue.add(cexResult.fee).setScale(4, RoundingMode.HALF_UP)
            netProfitUsd         = dexReceivedGross
                .subtract(poolFeeUsd).subtract(cexPaidUsd).subtract(gasCostUsd)
                .setScale(4, RoundingMode.HALF_UP)
        } else {
            // DEX_BUY: exactIn de USDC. confirmedAmount = output (base tokens recebidos).
            // Custo DEX bruto = output * dexPrice (valor nominal dos tokens recebidos).
            // Taxa de pool = pairPoolFeePct * dexPaidGross (custo adicional sobre o valor trocado).
            val dexPaidGross   = confirmedAmount.multiply(dexPrice).setScale(4, RoundingMode.HALF_UP)
            poolFeeUsd         = pairPoolFeePct.multiply(dexPaidGross).setScale(4, RoundingMode.HALF_UP)
            val cexReceivedUsd = cexResult.filledValue.subtract(cexResult.fee).setScale(4, RoundingMode.HALF_UP)
            netProfitUsd       = cexReceivedUsd
                .subtract(dexPaidGross).subtract(poolFeeUsd).subtract(gasCostUsd)
                .setScale(4, RoundingMode.HALF_UP)
        }

        // Verifica self-arbitrage após confirmação — threshold configurável por par (default 2%)
        val selfArbDetected = detectSelfArbitrage(pair, cexResult, direction, activeCex)

        val latencyMs = System.currentTimeMillis() - tradeStart
        val sizeUsd   = confirmedAmount.multiply(cexMidPrice).setScale(4, RoundingMode.HALF_UP)

        log.info(
            "[HEDGE][{}] HEDGE_SUCCESS  side={}  size={}  dex={}  cex={}  spread={}%  net=\${}",
            pair.id, direction.label, confirmedAmount.setScale(6, RoundingMode.HALF_UP),
            dexPrice.setScale(4, RoundingMode.HALF_UP), cexFillPrice.setScale(4, RoundingMode.HALF_UP),
            lockedSpreadPct, netProfitUsd,
        )

        hedgeRepo.deleteById(pendingEntry.id)

        publisher.publishEvent(TradeResultEvent(
            status          = TradeStatus.SUCCESS,
            pairId          = pair.id,
            direction       = direction,
            dexTxHash       = dexTxHash,
            cexOrderId      = cexResult.orderId,
            sizeBase        = confirmedAmount,
            sizeUsd         = sizeUsd,
            dexPrice        = dexPrice,
            cexPrice        = cexFillPrice,
            gasCostUsd      = gasCostUsd,
            cexFeeUsd       = cexFee,
            poolFeeUsd      = poolFeeUsd,
            netProfitUsd    = netProfitUsd,
            latencyMs       = latencyMs,
            selfArbDetected = selfArbDetected,
            dexLatencyMs    = dexLatencyMs,
            cexLatencyMs    = cexLatencyMs,
            tradeType       = tradeType,
        ))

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

    // ─── Helpers privados ─────────────────────────────────────────────────────

    /**
     * Detecta self-arbitrage comparando o fill real da CEX com o preço de mercado
     * imediatamente após a execução.
     *
     * Se o fill foi mais de [thresholdPct] melhor que o mercado atual,
     * provavelmente o bot moveu o próprio book com sua ordem.
     *
     * @return true se self-arbitrage detectado
     */
    internal fun detectSelfArbitrage(
        pair:      PairConfig,
        cexResult: CexOrderResult,
        direction: TradeDirection,
        activeCex: CexTradeClient = cex,
    ): Boolean {
        val effectiveThreshold = pair.selfArbThresholdPct ?: DEFAULT_SELF_ARB_THRESHOLD
        
        // Tenta recuperar do WebSocket via Registry em O(1); senão faz fallback via REST API.
        val book = cexRegistry.getBook(activeCex.exchangeId(), pair.cexTradingProductId)
        
        val (bid, ask) = try {
            if (book != null && book.bids.isNotEmpty() && book.asks.isNotEmpty()) {
                Pair(book.bids.first().price, book.asks.first().price)
            } else {
                activeCex.getBestBidAsk(pair.cexTradingProductId)
            }
        } catch (e: Exception) {
            log.warn("[HEDGE][{}] Self-arb check falhou (WebSocket & REST fallback): {} — assumindo não-detectado",
                pair.id, e.message)
            return false
        }

        val marketPrice = when (direction) {
            TradeDirection.DEX_SELL -> ask
            TradeDirection.DEX_BUY  -> bid
        }

        if (marketPrice <= BigDecimal.ZERO) return false

        val fillVsMarket = cexResult.avgFillPrice
            .subtract(marketPrice).abs()
            .divide(marketPrice, 8, RoundingMode.HALF_UP)

        return if (fillVsMarket > effectiveThreshold) {
            log.error(
                "[HEDGE][{}] SELF_ARBITRAGE_DETECTED — fill={} market_now={} divergencia={}% " +
                "Lucro reportado pode ser ficticio.",
                pair.id,
                cexResult.avgFillPrice.setScale(4),
                marketPrice.setScale(4),
                fillVsMarket.multiply(BigDecimal("100")).setScale(2, RoundingMode.HALF_UP),
            )
            true
        } else false
    }

    /**
     * Fecha uma posição de hedge aberta executando ordens inversas em DEX e CEX.
     *
     * PRÉ-CONDIÇÃO: entry.status == CLOSING (reservado pelo ExitEngineService via CAS).
     *
     * Direções de saída (inversas à entrada):
     *   Entrada DEX_BUY  → Saída: DEX_SELL + CEX BUY
     *   Entrada DEX_SELL → Saída: DEX_BUY  + CEX SELL
     *
     * Para PERP na CEX:
     *   OKX SWAP: a ordem com tradeType=PERP no lado oposto fecha a posição existente.
     *   O OkxTradeClient usa posSide oposto automaticamente quando tradeType=PERP.
     */
    fun closeHedgePosition(
        entry:                HedgeEntry,
        exitDexPrice:         BigDecimal,
        exitCexExpectedPrice: BigDecimal,
        exitCexClient:        CexTradeClient,
        pair:                 PairConfig,
    ): HedgeCloseResult {
        require(entry.status == HedgeStatus.CLOSING) {
            "[HEDGE-EXIT][${entry.pair}] closeHedgePosition requer status=CLOSING, " +
            "mas entry.status=${entry.status}. ExitEngineService deve chamar " +
            "compareAndSetClosing() antes de invocar este método."
        }

        val closeStart        = System.currentTimeMillis()
        val exitDirection     = entry.direction.inverse()
        val exitClientOrderId = UUID.randomUUID().toString().replace("-", "")
        val sizeToClose       = entry.filledSize ?: entry.sizeBase

        log.info(
            "[HEDGE-EXIT][{}] Fechando posição {} size={} tradeType={} via {}",
            entry.pair, exitDirection.label,
            sizeToClose.setScale(6, RoundingMode.HALF_UP),
            entry.tradeType, entry.exchangeId,
        )

        // ── Perna DEX (saída) ─────────────────────────────────────────────────
        val dexStart  = System.currentTimeMillis()
        val dexResult: DexSwapResult = try {
            executeDexLeg(pair, exitDirection, sizeToClose, exitDexPrice)
        } catch (e: Exception) {
            log.error("[HEDGE-EXIT][{}] DEX de saída falhou: {}", entry.pair, e.message, e)
            return HedgeCloseResult(
                success      = false,
                error        = "DEX exit exception: ${e.message}",
                revertToOpen = true,
            )
        }
        val dexExitLatencyMs = System.currentTimeMillis() - dexStart

        if (!dexResult.success) {
            log.warn("[HEDGE-EXIT][{}] DEX de saída reverteu: {}. Revertendo para OPEN.",
                entry.pair, dexResult.revertReason)
            return HedgeCloseResult(
                success      = false,
                error        = dexResult.revertReason ?: "DEX exit revert",
                revertToOpen = true,
            )
        }

        val exitDexTxHash    = dexResult.txHash
        val confirmedExitAmt = dexResult.actualOutputAmount ?: sizeToClose
        val cexExitSide      = exitDirection.cexSide

        // ── Perna CEX (saída) ─────────────────────────────────────────────────
        // Fluxo de prioridade:
        //   1. Tenta saída como Maker (Post-Only) via MakerExitStrategy — taxa ~0.00%-0.02%
        //   2. Se maker não disponível ou timeout: escala para taker (market/IOC) — taxa ~0.04%-0.05%
        //
        // Para PERP: tradeType=PERP faz o OkxTradeClient enviar posSide oposto,
        // que fecha o contrato existente sem abrir nova posição.
        // reduceOnly=true garante que não abre nova posição caso o estado CEX divirja
        // (ex: posição já foi parcialmente fechada por outro processo).
        val isPerp        = entry.tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP
        val cexStart: Long = System.currentTimeMillis()

        // ── Tentativa Maker (Post-Only) ───────────────────────────────────────
        var cexExitResult: CexOrderResult? = null
        var usedMaker = false

        if (makerExitStrategy != null && makerExitStrategy.makerExitEnabled) {
            val exitBook = try {
                cexRegistryProvider.getObject().getBook(entry.exchangeId, pair.cexTradingProductId)
                    ?: exitCexClient.getOrderBookDepth(pair.cexTradingProductId, levels = 10)
            } catch (e: Exception) { null }

            if (exitBook != null) {
                val makerResult = makerExitStrategy.attemptMakerExit(
                    cexClient       = exitCexClient,
                    productId       = pair.cexTradingProductId,
                    exitSide        = cexExitSide,
                    size            = confirmedExitAmt,
                    book            = exitBook,
                    tradeType       = entry.tradeType,
                    reduceOnly      = isPerp,
                    cexBaseDecimals = pair.cexBaseDecimals,
                )
                cexExitResult = makerResult.result
                usedMaker     = makerResult.usedMaker
                if (usedMaker) {
                    log.info("[HEDGE-EXIT][{}] CEX saída via MAKER (Post-Only) — fee reduzida", entry.pair)
                }
            }
        }

        // ── Fallback Taker (market/IOC) — quando maker não disponível ou timeout ───
        if (cexExitResult == null || !cexExitResult.filled) {
            if (usedMaker) {
                log.info("[HEDGE-EXIT][{}] Maker timeout — escalando para taker", entry.pair)
            }
            cexExitResult = try {
                val baseSize  = if (cexExitSide == "SELL")
                    confirmedExitAmt.setScale(pair.cexBaseDecimals, RoundingMode.DOWN) else null
                val quoteSize = if (cexExitSide == "BUY")
                    confirmedExitAmt.multiply(exitCexExpectedPrice).setScale(2, RoundingMode.HALF_UP) else null
                val exitPriceLimit = if (cexExitSide == "BUY")
                    exitCexExpectedPrice.multiply(BigDecimal.ONE.add(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
                else
                    exitCexExpectedPrice.multiply(BigDecimal.ONE.subtract(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
                exitCexClient.placeMarketOrder(
                    productId     = pair.cexTradingProductId,
                    side          = cexExitSide,
                    baseSize      = baseSize,
                    quoteSize     = quoteSize,
                    clientOrderId = exitClientOrderId,
                    tradeType     = entry.tradeType,
                    reduceOnly    = isPerp,
                    priceLimit    = exitPriceLimit,
                )
            } catch (e: Exception) {
                log.warn("[HEDGE-EXIT][{}] CEX de saída falhou (1ª tentativa): {}", entry.pair, e.message)
                executeCexWithRetry(pair, cexExitSide, confirmedExitAmt,
                    exitCexExpectedPrice, exitClientOrderId, exitCexClient, entry.tradeType, reduceOnly = isPerp)
            }
        }
        val cexExitLatencyMs = System.currentTimeMillis() - cexStart

        if (cexExitResult == null || !cexExitResult.filled) {
            // CRITICAL: DEX exit já foi confirmado on-chain mas CEX exit falhou.
            // NÃO deixar em CLOSING — o stale recovery reverteria para OPEN e o ExitEngine
            // tentaria fechar de novo, executando OUTRO DEX trade (loop destrutivo).
            // Marca como ORPHAN para bloquear re-execução automática.
            log.error(
                "[HEDGE-EXIT][{}] EXIT SPLIT FILL → ORPHAN — DEX exit tx={} confirmado on-chain, " +
                "CEX exit esgotou retries. Posição marcada ORPHAN — intervenção manual necessária. " +
                "NÃO reverter para OPEN (previne loop de re-execução DEX).",
                entry.pair, exitDexTxHash,
            )
            hedgeRepo.save(entry.copy(status = com.uniswap.lab.domain.hedge.HedgeStatus.ORPHAN))
            publisher.publishEvent(HedgeClosedEvent(
                entryId         = entry.id,
                pairId          = entry.pair,
                success         = false,
                error           = "CEX exit not filled after retries — marked ORPHAN",
                realizedPnlUsd  = BigDecimal.ZERO,
                fundingFeesPaid = entry.accumulatedFundingFees ?: BigDecimal.ZERO,
                exitDexTxHash   = exitDexTxHash,
                exitCexOrderId  = cexExitResult?.orderId,
                latencyMs       = System.currentTimeMillis() - closeStart,
            ))
            return HedgeCloseResult(success = false, error = "CEX exit split fill — ORPHAN")
        }

        val exitCexFillPrice  = cexExitResult.avgFillPrice
        // fee OKX já está em quote currency (USDC) — usar diretamente como USD.
        // Fallback via taker rate × notional quando API retorna zero.
        val exitCexFeeUsd     = cexExitResult.fee
            .setScale(4, RoundingMode.HALF_UP)
            .takeIf { it > BigDecimal.ZERO }
            ?: cexFeeProvider.getTakerFeeRate(entry.exchangeId)
                .multiply(cexExitResult.filledSize.multiply(exitCexFillPrice))
                .setScale(4, RoundingMode.HALF_UP)
        val totalLatencyMs    = System.currentTimeMillis() - closeStart
        val fundingFeesPaid   = entry.accumulatedFundingFees ?: BigDecimal.ZERO

        // exitGasCostUsd: custo real do gas de saída estimado via oracle.
        // Fallback para exitDexPrice quando o feed de preço estiver indisponível.
        val ethPriceUsdExit    = priceFeed.getLatestPriceFor("ETH-USDT") ?: exitDexPrice
        val exitGasCostUsdCalc = BigDecimal(GAS_ESTIMATE.multiply(currentGasPriceWei()))
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(ethPriceUsdExit).setScale(4, RoundingMode.HALF_UP)

        // Único save: usa o retorno de markClosed (estado já CLOSED) para evitar
        // sobrescrever status/resolvedAt com o objeto `entry` original (stale).
        val closedEntry = hedgeRepo.markClosed(
            id             = entry.id,
            exitDexPrice   = exitDexPrice,
            exitCexPrice   = exitCexFillPrice,
            exitGasCostUsd = exitGasCostUsdCalc,
            netPnlUsd      = null,  // ExitEngineService calcula e persiste o netPnlUsd final
        )
        if (closedEntry != null) hedgeRepo.save(closedEntry.copy(exitCexFeeUsd = exitCexFeeUsd))
        // Decrementa contador PERP ao fechar posição — O(1), sem I/O
        if (entry.tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP) {
            if (entry.isShadow) {
                openShadowPerpPositions.updateAndGet { maxOf(0, it - 1) }
            } else {
                openPerpPositions.updateAndGet { maxOf(0, it - 1) }
            }
        }

        log.info(
            "[HEDGE-EXIT][{}] POSITION_CLOSED  exitDir={}  dexExit={}  cexExit={}  " +
            "fundingPaid=\${}  latency={}ms",
            entry.pair, exitDirection.label,
            exitDexPrice.setScale(4, RoundingMode.HALF_UP),
            exitCexFillPrice.setScale(4, RoundingMode.HALF_UP),
            fundingFeesPaid.setScale(4, RoundingMode.HALF_UP),
            totalLatencyMs,
        )

        publisher.publishEvent(HedgeClosedEvent(
            entryId         = entry.id,
            pairId          = entry.pair,
            success         = true,
            error           = null,
            realizedPnlUsd  = BigDecimal.ZERO,
            fundingFeesPaid = fundingFeesPaid,
            exitDexTxHash   = exitDexTxHash,
            exitCexOrderId  = cexExitResult.orderId,
            exitDexPrice    = exitDexPrice,
            exitCexPrice    = exitCexFillPrice,
            entryDexPrice   = entry.avgFillPrice,
            entryCexPrice   = entry.avgFillPrice,
            sizeBase        = confirmedExitAmt,
            tradeType       = entry.tradeType,
            latencyMs       = totalLatencyMs,
            dexLatencyMs    = dexExitLatencyMs,
            cexLatencyMs    = cexExitLatencyMs,
        ))

        return HedgeCloseResult(
            success        = true,
            exitDexPrice   = exitDexPrice,
            exitCexPrice   = exitCexFillPrice,
            exitDexTxHash  = exitDexTxHash,
            exitCexOrderId = cexExitResult.orderId,
        )
    }

    /**
     * Executa a ordem CEX com retry automático (até [CEX_RETRY_COUNT] tentativas).
     * Usa [expectedFillPrice] como referência de preço para sizing da ordem BUY.
     * [reduceOnly] é passado para PERP close orders — impede abertura de nova posição em retry.
     */
    private fun executeCexWithRetry(
        pair:              PairConfig,
        cexSide:           String,
        amount:            BigDecimal,
        expectedFillPrice: BigDecimal,
        clientOrderId:     String,
        activeCex:         CexTradeClient = cex,
        tradeType:         CexTradeType   = CexTradeType.SPOT,
        reduceOnly:        Boolean        = false,
    ): CexOrderResult? {
        for (i in 0 until CEX_RETRY_COUNT) {
            Thread.sleep(CEX_RETRY_DELAYS_MS[i])
            log.warn("[HEDGE][{}] CEX retry {}/{}", pair.id, i + 1, CEX_RETRY_COUNT)
            try {
                val retryId   = "${clientOrderId.take(29)}r${i}"
                val baseSize  = if (cexSide == "SELL")
                    amount.setScale(pair.cexBaseDecimals, RoundingMode.DOWN) else null
                val quoteSize = if (cexSide == "BUY")
                    amount.multiply(expectedFillPrice).setScale(2, RoundingMode.HALF_UP) else null
                val priceLimit = if (cexSide == "BUY")
                    expectedFillPrice.multiply(BigDecimal.ONE.add(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
                else
                    expectedFillPrice.multiply(BigDecimal.ONE.subtract(CEX_SLIPPAGE_PCT)).setScale(8, RoundingMode.HALF_UP)
                return activeCex.placeMarketOrder(pair.cexTradingProductId, cexSide, baseSize, quoteSize, retryId, tradeType, reduceOnly, priceLimit)
            } catch (e: Exception) {
                log.warn("[HEDGE][{}] CEX retry {} falhou: {}", pair.id, i + 1, e.message)
            }
        }
        log.error("[HEDGE][{}] CEX esgotada após {} retries — SPLIT FILL iminente.",
            pair.id, CEX_RETRY_COUNT)
        return null
    }

    // ─── Routing DEX por protocolo ────────────────────────────────────────────

    /**
     * Roteia a execução DEX para o adapter correto com base em [PairConfig.dexProtocol].
     *
     * - [DexProtocol.UNISWAP_V4]: delega ao [ExecutionService] legado, preservando a otimização
     *   de [preloadedSqrtPrice] (evita um eth_call de getSlot0 por trade).
     * - Outros protocolos: delega ao [DexAdapterRegistry] → adapter específico.
     *
     * Retorna [DexSwapResult] unificado para que o caller não precise distinguir protocolos.
     */
    private fun executeDexLeg(
        pair:               PairConfig,
        direction:          TradeDirection,
        amount:             BigDecimal,
        dexPrice:           BigDecimal,
        expectedMetrics:    TradeMetrics?  = null,
        preloadedSqrtPrice: BigInteger?    = null,
    ): DexSwapResult {
        return if (pair.dexProtocol == DexProtocol.UNISWAP_V4) {
            val r = dex.executePairTrade(
                pair               = pair,
                direction          = direction,
                amount             = amount,
                dexPrice           = dexPrice,
                expectedMetrics    = expectedMetrics,
                preloadedSqrtPrice = preloadedSqrtPrice,
            )
            DexSwapResult(
                success            = r.success,
                txHash             = r.txHash,
                revertReason       = r.revertReason,
                gasUsed            = r.gasUsed,
                actualOutputAmount = r.actualOutputAmount,
            )
        } else {
            dexRegistry.forPair(pair).executeSwap(
                pair                = pair,
                direction           = direction,
                amount              = amount,
                dexPrice            = dexPrice,
                slippageOverrideBps = null,
            )
        }
    }
}

/**
 * Resultado do fechamento de uma posição de hedge.
 */
data class HedgeCloseResult(
    val success:          Boolean,
    val exitDexPrice:     BigDecimal? = null,
    val exitCexPrice:     BigDecimal? = null,
    val exitDexTxHash:    String?     = null,
    val exitCexOrderId:   String?     = null,
    val error:            String?     = null,
    /** true = reverter para OPEN no repositório (DEX falhou, tenta no próximo ciclo) */
    val revertToOpen:     Boolean     = false,
)
