package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.HedgeCloseResult
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

/**
 * Motor de saída — monitora posições abertas e fecha aquelas
 * que atingem o critério de P&L mínimo ou que excedem a idade máxima.
 *
 * Ciclo de vida de uma posição:
 *   HedgedExecutionService → HedgeEntry(OPEN)
 *   ExitEngineService a cada 5s → calcExitViability → compareAndSetClosing → closeHedgePosition
 *   HedgedExecutionService.closeHedgePosition → HedgeEntry(CLOSED) + HedgeClosedEvent
 *
 * Thread safety: fixedDelay garante execução single-threaded.
 */
@Service
@ConditionalOnProperty(
    prefix = "arbitrage.exit",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class ExitEngineService(
    private val hedgeRepo:          HedgeRepository,
    private val pairConfigProvider: PairConfigProvider,
    private val poolReader:         PoolStateReader,
    private val dexRegistry:        DexAdapterRegistry,
    private val cexRegistry:        CexClientRegistry,
    private val cexFeeProvider:     CexFeeProvider,
    private val hedgedExecution:    HedgedExecutionService,
    private val props:              ExitEngineProperties,
    private val alertNotifier: AlertNotifier,
    private val gasPriceOracle:     GasPriceOracle,
    private val priceFeed:          PriceFeed,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double = 0.1,
    /** Kill-switch global de P&L — quando dispara, força close de PERPs. Nullable para compatibilidade. */
    private val globalKillSwitch: com.uniswap.lab.core.risk.GlobalKillSwitch? = null,
    /**
     * Fonte de tempo para TTL de caches internos. Injetável para permitir testes
     * determinísticos do cache de preço DEX sem dependência de `mockkStatic(System::class)`.
     * Em produção, delegado a [System.currentTimeMillis].
     */
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger(ExitEngineService::class.java)

    /**
     * Contador de reversões stale CLOSING → OPEN por posição.
     * Se uma posição já foi revertida 2×, provavelmente a tx DEX foi minerada
     * mas o receipt polling falhou. Marca como ORPHAN em vez de OPEN para
     * evitar loop de re-execução DEX (double-close).
     */
    private val staleRevertCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

    companion object {
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val GAS_UNITS   = BigDecimal("200000")

        /**
         * TTL do preço DEX cacheado por par. Alinha-se ao TTL do BaseArbEngine
         * (RPC_DEX_PRICE_TTL_MS) e é muito maior que o tick de 5s do scheduler —
         * sem esse cache, cada posição aberta gera 2+ eth_call por tick, o que
         * domina o custo RPC conforme o número de posições cresce.
         */
        private const val DEX_PRICE_TTL_MS = 30_000L
    }

    /** Cache TTL de preço DEX por pair.id — invalidado via timestamp. */
    private val dexPriceCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<BigDecimal, Long>>()

    /** Gas price em wei — prioriza leitura dinâmica do GasPriceOracle, fallback para config YAML. */
    private fun currentGasPriceWei(): BigDecimal {
        return try {
            gasPriceOracle.fetchEip1559Params().effectiveGasPriceWei.toBigDecimal()
        } catch (e: Exception) {
            log.debug("[EXIT-ENGINE] GasPriceOracle fallback — usando config YAML: {}", e.message)
            BigDecimal(gasPriceGwei.toString()).multiply(BigDecimal("1000000000"))
        }
    }

    @Scheduled(fixedDelayString = "\${arbitrage.exit.check-interval-ms:5000}")
    fun evaluate() {
        try {
            evaluateOpenPositions()
        } catch (e: Exception) {
            log.error("[EXIT-ENGINE] Exceção não tratada: {}", e.message, e)
        }
    }

    private fun evaluateOpenPositions() {
        // ── Kill-switch: fecha emergencialmente TODAS as posições PERP abertas ──
        // Quando o kill-switch global dispara, o bot para de abrir novas posições
        // mas as PERPs existentes continuam acumulando funding fees.
        // Este bloco força o fechamento imediato para proteger capital.
        if (globalKillSwitch?.isKillSwitchTriggered() == true) {
            val openPerps = hedgeRepo.findAllOpen().filter { it.tradeType == CexTradeType.PERP }
            if (openPerps.isNotEmpty()) {
                val pairConfigMap = pairConfigProvider.activePairs().associateBy { it.id }
                log.error(
                    "[EXIT-ENGINE] KILL-SWITCH ATIVO — forçando close de {} posição(ões) PERP abertas.",
                    openPerps.size,
                )
                for (entry in openPerps) {
                    val pair = pairConfigMap[entry.pair] ?: continue
                    try {
                        attemptClose(entry, pair, reason = "KILL_SWITCH_EMERGENCY")
                    } catch (e: Exception) {
                        log.error("[EXIT-ENGINE][{}] Falha no emergency close PERP {}: {}",
                            entry.pair, entry.id.value, e.message, e)
                    }
                }
            }
            return // Não avalia novas saídas enquanto kill-switch ativo
        }

        // ── Recuperação de CLOSING travados (stale timeout) ────────────────────
        // Uma posição em CLOSING por mais de staleClosingTimeoutMs provavelmente
        // teve o processo reiniciado durante a execução. Reverte para OPEN para
        // nova tentativa de fechamento — MAS limita a 2 reversões por posição.
        // Após 2 reversões, marca como ORPHAN para evitar double-close:
        // se a tx DEX de saída foi minerada mas o receipt polling falhou,
        // reverter para OPEN causaria execução de SEGUNDA tx DEX (loop destrutivo).
        val staleBefore = Instant.now().minusMillis(props.staleClosingTimeoutMs)
        val staleClosing = hedgeRepo.findStaleClosing(staleBefore)
        for (stale in staleClosing) {
            val key = stale.id.value.toString()
            val reverts = staleRevertCount.merge(key, 1, Int::plus) ?: 1
            if (reverts > 2) {
                log.error(
                    "[EXIT-ENGINE][{}] Posição {} presa em CLOSING após {} reversões — " +
                    "provável double-close. Marcando como ORPHAN para intervenção manual.",
                    stale.pair, stale.id.value, reverts,
                )
                hedgeRepo.save(stale.copy(status = HedgeStatus.ORPHAN))
                alertNotifier.sendTradeNotification(
                    side     = "STALE_CLOSING_ORPHAN[${stale.pair}]",
                    amount   = stale.sizeBase,
                    deltaUsd = BigDecimal.ZERO,
                    totalUsd = BigDecimal.ZERO,
                    txHash   = "id=${stale.id.value}",
                )
                staleRevertCount.remove(key)
            } else {
                log.warn(
                    "[EXIT-ENGINE][{}] Posição {} presa em CLOSING há mais de {}ms — " +
                    "revertendo para OPEN (tentativa {}/2).",
                    stale.pair, stale.id.value, props.staleClosingTimeoutMs, reverts,
                )
                hedgeRepo.save(stale.copy(status = HedgeStatus.OPEN))
            }
        }

        val openEntries = hedgeRepo.findAllOpen()
        if (openEntries.isEmpty()) return

        log.debug("[EXIT-ENGINE] {} posição(ões) OPEN para avaliação.", openEntries.size)

        val pairConfigMap = pairConfigProvider.activePairs().associateBy { it.id }

        for (entry in openEntries) {
            val pair = pairConfigMap[entry.pair]
            if (pair == null) {
                log.warn("[EXIT-ENGINE][{}] PairConfig não encontrado — par desativado?", entry.pair)
                continue
            }
            try {
                evaluateEntry(entry, pair)
            } catch (e: Exception) {
                log.error("[EXIT-ENGINE][{}] Erro ao avaliar posição {}: {}",
                    entry.pair, entry.id.value, e.message, e)
            }
        }
    }

    private fun evaluateEntry(entry: HedgeEntry, pair: PairConfig) {
        // Guard Split Fill: posição com filled=false significa que a leg CEX não foi executada
        // (split fill ou orphan não processado). O ExitEngine não pode fechar via ordem inversa
        // CEX pois não há posição aberta na exchange — isso criaria uma posição indesejada.
        // O HedgeReconciliationService resolverá no próximo restart, ou o operador deve intervir.
        if (!entry.filled) {
            log.warn(
                "[EXIT-ENGINE][{}] Posição {} tem filled=false (split fill ou órfã sem CEX). " +
                "ExitEngine não pode fechar — aguardando reconciliação.",
                entry.pair, entry.id.value,
            )
            return
        }

        val ageMs = Duration.between(entry.createdAt, Instant.now()).toMillis()
        
        // 1. Hard Timeout Guard
        if (props.timeBasedTimeoutsEnabled) {
            val hardMaxAge = props.hardMaxPositionAgeMs
            if (hardMaxAge != null && ageMs >= hardMaxAge) {
                log.warn("[EXIT-ENGINE][{}] Posição {} atingiu Hard Timeout ({}ms) — fechando a mercado.",
                    entry.pair, entry.id.value, ageMs)
                attemptClose(entry, pair, reason = "HARD_MAX_AGE_EXCEEDED")
                return
            }
        }

        // 2. Dynamic Funding Guard para PERP
        if (entry.tradeType == CexTradeType.PERP) {
            val fundingLoss = entry.accumulatedFundingFees ?: BigDecimal.ZERO
            val fillPrice = entry.avgFillPrice ?: BigDecimal.ONE
            val size = entry.filledSize ?: entry.sizeBase
            val notionalUsd = size.multiply(fillPrice)
            // Override por par tem precedência sobre o guard global.
            val guardPct = pair.perpFundingGuardPct ?: props.perpFundingGuardPct
            val maxLossUsd = notionalUsd.multiply(guardPct)

            if (fundingLoss >= maxLossUsd && maxLossUsd > BigDecimal.ZERO) {
                log.error(
                    "[EXIT-ENGINE][{}] PERP EMERGENCY CLOSE — funding fees acumuladas=\${} " +
                    "excedem o limite dinâmico de \${} ({}% do nocional de \${}). Abandono de barco.",
                    entry.pair, fundingLoss.setScale(4, RoundingMode.HALF_UP),
                    maxLossUsd.setScale(4, RoundingMode.HALF_UP),
                    guardPct.multiply(BigDecimal("100")).setScale(2, RoundingMode.HALF_UP),
                    notionalUsd.setScale(2, RoundingMode.HALF_UP)
                )
                attemptClose(entry, pair, reason = "PERP_FUNDING_GUARD_EXCEEDED")
                return
            }
        }

        val viability = calcExitViability(entry, pair) ?: return

        // 3. Avaliação de Lucro (Target) ou Break-Even (Soft Timeout)
        if (props.timeBasedTimeoutsEnabled) {
            val softMaxAge = props.softMaxPositionAgeMs
            val isSoftExpired = softMaxAge != null && ageMs >= softMaxAge

            if (isSoftExpired && viability.estimatedExitPnl >= BigDecimal.ZERO) {
                log.info(
                    "[EXIT-ENGINE][{}] Soft Timeout Break-even acionado (idade={}ms): pnl=\${} reverseSpread={}%",
                    entry.pair, ageMs,
                    viability.estimatedExitPnl.setScale(4, RoundingMode.HALF_UP),
                    viability.reverseSpreadPct.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
                )
                attemptClose(entry, pair, viability = viability, reason = "SOFT_TIMEOUT_BREAKEVEN")
                return
            }
        }

        if (viability.estimatedExitPnl >= props.minExitProfitUsd) {
            log.info(
                "[EXIT-ENGINE][{}] Saída viável: pnl=\${} reverseSpread={}%",
                entry.pair,
                viability.estimatedExitPnl.setScale(4, RoundingMode.HALF_UP),
                viability.reverseSpreadPct.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
            )
            attemptClose(entry, pair, viability = viability, reason = "PROFIT_TARGET_MET")
        }
    }

    private fun calcExitViability(entry: HedgeEntry, pair: PairConfig): ExitViability? {
        val exitDirection = entry.direction.inverse()

        val exitDexPrice = try {
            fetchDexPrice(pair)
        } catch (e: Exception) {
            log.debug("[EXIT-ENGINE][{}] Falha ao ler DEX price: {}", entry.pair, e.message)
            null
        } ?: return null

        val cexClient = cexRegistry.getClient(entry.exchangeId) ?: return null

        val book: OrderBookDepth = try {
            cexRegistry.getBook(entry.exchangeId, pair.cexTradingProductId)
                ?: cexClient.getOrderBookDepth(pair.cexTradingProductId, levels = 10)
        } catch (e: Exception) {
            log.debug("[EXIT-ENGINE][{}] Falha ao ler order book: {}", entry.pair, e.message)
            return null
        }

        if (book.bestBid <= BigDecimal.ZERO || book.bestAsk <= BigDecimal.ZERO) return null

        val exitCexPrice = when (exitDirection) {
            TradeDirection.DEX_SELL -> book.bestAsk
            TradeDirection.DEX_BUY  -> book.bestBid
        }

        val sizeToClose  = entry.filledSize ?: entry.sizeBase
        val tradeSizeUsd = sizeToClose.multiply(exitDexPrice).setScale(4, RoundingMode.HALF_UP)

        val exitSpreadPct = when (exitDirection) {
            TradeDirection.DEX_SELL ->
                exitDexPrice.subtract(exitCexPrice).divide(exitCexPrice, 8, RoundingMode.HALF_UP)
            TradeDirection.DEX_BUY  ->
                exitCexPrice.subtract(exitDexPrice).divide(exitDexPrice, 8, RoundingMode.HALF_UP)
        }

        // Fix: Removed the shortcut that hardcoded `estimatedExitPnl` to 0.00 when `exitSpreadPct <= BigDecimal.ZERO`.
        // If the spread is negative, we MUST calculate the actual negative PNL so the Exit Engine
        // can correctly reject unprofitable soft-timeout closures.

        val exitSpreadUsd = exitSpreadPct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        // Gas é pago em ETH na Base L2 — usar preço ETH, não preço do token base do par.
        // Para pares não-ETH (LINK, cbETH), usar exitDexPrice daria custo incorreto.
        val ethPriceUsd   = priceFeed.getLatestPriceFor("ETH-USDT") ?: exitDexPrice
        val gasCostUsd    = GAS_UNITS.multiply(currentGasPriceWei())
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(ethPriceUsd).setScale(4, RoundingMode.HALF_UP)
        val poolFeePct    = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd    = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val fundingCost   = entry.accumulatedFundingFees ?: BigDecimal.ZERO
        // Taxa CEX de saída estimada para decisão de viabilidade
        val exitCexFeeEst = cexFeeProvider.getTakerFeeRate(entry.exchangeId)
            .multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val estimatedPnl  = exitSpreadUsd
            .subtract(gasCostUsd)
            .subtract(poolFeeUsd)
            .subtract(fundingCost)
            .subtract(exitCexFeeEst)
            .setScale(4, RoundingMode.HALF_UP)

        return ExitViability(
            exitDexPrice         = exitDexPrice,
            exitCexExpectedPrice = exitCexPrice,
            reverseSpreadPct     = exitSpreadPct,
            estimatedExitPnl     = estimatedPnl,
            exitDirection        = exitDirection,
        )
    }

    private fun calculateFinalPnl(entry: HedgeEntry, exitDexPrice: BigDecimal, exitCexPrice: BigDecimal, viability: ExitViability?): BigDecimal {
        val size     = entry.filledSize ?: entry.sizeBase
        val entryDex = entry.entryDexPrice ?: BigDecimal.ZERO
        val entryCex = entry.avgFillPrice  ?: BigDecimal.ZERO

        val dexPnl = if (entry.direction == TradeDirection.DEX_BUY)
            exitDexPrice.subtract(entryDex).multiply(size)
        else
            entryDex.subtract(exitDexPrice).multiply(size)

        val cexPnl = if (entry.direction == TradeDirection.DEX_BUY)
            entryCex.subtract(exitCexPrice).multiply(size)
        else
            exitCexPrice.subtract(entryCex).multiply(size)

        // Todos os friction costs: gass (entrada+saída) + funding + taxas CEX (entrada+saída)
        val totalFriction = (entry.entryGasCostUsd  ?: BigDecimal.ZERO)
            .add(entry.exitGasCostUsd              ?: BigDecimal.ZERO)
            .add(entry.accumulatedFundingFees      ?: BigDecimal.ZERO)
            .add(entry.entryCexFeeUsd              ?: BigDecimal.ZERO)
            .add(entry.exitCexFeeUsd               ?: BigDecimal.ZERO)

        return dexPnl.add(cexPnl).subtract(totalFriction).setScale(4, RoundingMode.HALF_UP)
    }

    private fun attemptClose(
        entry:     HedgeEntry,
        pair:      PairConfig,
        viability: ExitViability? = null,
        reason:    String,
    ) {
        // --- Fluxo Especial: SHADOW MODE ---
        if (entry.status == HedgeStatus.SHADOW_OPEN) {
            val exitDex = viability?.exitDexPrice
                ?: runCatching { fetchDexPrice(pair) }.getOrNull() ?: return

            val exitCex = viability?.exitCexExpectedPrice
                ?: runCatching {
                    val exitDirection = entry.direction.inverse()
                    val book = cexRegistry.getBook(entry.exchangeId, pair.cexTradingProductId)
                        ?: cexRegistry.getClient(entry.exchangeId)
                            ?.getOrderBookDepth(pair.cexTradingProductId, levels = 5)
                    when (exitDirection) {
                        TradeDirection.DEX_SELL -> book?.bestAsk
                        TradeDirection.DEX_BUY  -> book?.bestBid
                    }
                }.getOrNull()
                ?: exitDex.also {
                    log.warn("[SHADOW-EXIT][{}] CEX price indisponível — usando DEX como proxy (ledger degradado).", entry.pair)
                }

            // Estima fee CEX de saída simulada e injeta no entry para calculateFinalPnl contabilizá-la
            val sizeToClose   = entry.filledSize ?: entry.sizeBase
            val exitCexFeeEst = cexFeeProvider.getTakerFeeRate(entry.exchangeId)
                .multiply(sizeToClose.multiply(exitCex)).setScale(4, RoundingMode.HALF_UP)
            val entryForCalc  = entry.copy(exitCexFeeUsd = exitCexFeeEst)

            val shadowPnl = calculateFinalPnl(entryForCalc, exitDex, exitCex, viability)

            log.info("[SHADOW-EXIT][{}] Fechamento simulado: reason={} pnl=\${} (entryCexFee=\${} exitCexFeeEst=\${})",
                entry.pair, reason, shadowPnl,
                entry.entryCexFeeUsd ?: BigDecimal.ZERO, exitCexFeeEst)

            // Único save: usa o retorno de markClosed (estado já SHADOW_CLOSED) para evitar
            // sobrescrever status/netPnlUsd com o objeto `entry` original (stale).
            val closed = hedgeRepo.markClosed(
                id             = entry.id,
                exitDexPrice   = exitDex,
                exitCexPrice   = exitCex,
                exitGasCostUsd = null,
                netPnlUsd      = shadowPnl,
            )
            if (closed != null) {
                // Decrementar ANTES do save: se o save lançar exceção, a posição já está
                // marcada como fechada no DB (via markClosed) e o contador refletirá isso.
                // Evita drift permanente do contador que pausaria engines indefinidamente.
                hedgedExecution.decrementShadowPerpCount()
                hedgeRepo.save(closed.copy(exitCexFeeUsd = exitCexFeeEst))
                
                // Notifica simulação de fechamento no canal de alertas
                alertNotifier.sendTradeNotification(
                    side     = "POSITION_CLOSED_SHADOW[${entry.pair}]",
                    amount   = entry.sizeBase,
                    deltaUsd = shadowPnl,
                    totalUsd = BigDecimal.ZERO, // Opcional no fechamento
                    txHash   = "SHADOW_MODE",
                )
            } else {
                log.warn(
                    "[SHADOW-EXIT][{}] markClosed retornou null para id={} — posição já fechada " +
                    "ou não encontrada. Contador shadow NÃO decrementado (evita double-decrement).",
                    entry.pair, entry.id,
                )
            }
            return
        }

        val acquired = hedgeRepo.compareAndSetClosing(entry.id)
        if (!acquired) {
            log.debug("[EXIT-ENGINE][{}] CAS falhou — posição já em CLOSING.", entry.pair)
            return
        }
        
        // ... rest of the method (real close) ...
        val exitDexPrice    = viability?.exitDexPrice
            ?: runCatching { fetchDexPrice(pair) }.getOrNull()
            ?: run {
                log.error("[EXIT-ENGINE][{}] DEX price indisponível para fechar.", entry.pair)
                hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
                return
            }
        val exitCexExpected = viability?.exitCexExpectedPrice ?: exitDexPrice
        val cexClient       = cexRegistry.getClient(entry.exchangeId)
            ?: run {
                log.error("[EXIT-ENGINE][{}] Exchange {} não registrada.", entry.pair, entry.exchangeId)
                hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
                return
            }

        val result: HedgeCloseResult = try {
            hedgedExecution.closeHedgePosition(
                entry                = entry.markClosing(),
                exitDexPrice         = exitDexPrice,
                exitCexExpectedPrice = exitCexExpected,
                exitCexClient        = cexClient,
                pair                 = pair,
            )
        } catch (e: Exception) {
            log.error("[EXIT-ENGINE][{}] Exceção em closeHedgePosition: {}", entry.pair, e.message, e)
            hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
            return
        }

        if (!result.success && result.revertToOpen) {
            log.warn("[EXIT-ENGINE][{}] Fechamento falhou, revertendo para OPEN: {}",
                entry.pair, result.error)
            hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
        }

        if (result.success) {
            val finalExitDexPrice = result.exitDexPrice ?: exitDexPrice
            val finalExitCexPrice = result.exitCexPrice ?: exitCexExpected
            val finalNetPnl = calculateFinalPnl(entry, finalExitDexPrice, finalExitCexPrice, viability)

            log.info("[EXIT-ENGINE][{}] POSITION_FULLY_CLOSED reason={} real_pnl=\${}", 
                entry.pair, reason, finalNetPnl)

            hedgeRepo.markClosed(
                id             = entry.id,
                exitDexPrice   = finalExitDexPrice,
                exitCexPrice   = finalExitCexPrice,
                exitGasCostUsd = null,
                netPnlUsd      = finalNetPnl,
            )

            alertNotifier.sendTradeNotification(
                side     = "POSITION_CLOSED[${entry.pair}/$reason]",
                amount   = (entry.filledSize ?: entry.sizeBase)
                    .multiply(exitDexPrice).setScale(2, RoundingMode.HALF_UP),
                deltaUsd = finalNetPnl,
                totalUsd = BigDecimal.ZERO,
                txHash   = result.exitDexTxHash ?: "N/A",
            )
        }
    }

    /**
     * Preço DEX cacheado por [DEX_PRICE_TTL_MS] para o par informado. Entradas nulas
     * (falhas da fonte de preço) não são cacheadas — o próximo tick tenta novamente.
     * Visibilidade \`internal\` para permitir testes diretos do TTL sem precisar
     * acionar o \`evaluate\` scheduler inteiro.
     */
    internal fun fetchDexPrice(pair: PairConfig): BigDecimal? {
        val now    = nowMillis()
        val cached = dexPriceCache[pair.id]
        if (cached != null && (now - cached.second) < DEX_PRICE_TTL_MS) {
            return cached.first
        }
        val fresh = fetchDexPriceUncached(pair) ?: return null
        dexPriceCache[pair.id] = fresh to now
        return fresh
    }

    /** Roteia busca de preço DEX pelo protocolo configurado no par — sempre on-chain. */
    private fun fetchDexPriceUncached(pair: PairConfig): BigDecimal? =
        if (pair.dexProtocol == DexProtocol.UNISWAP_V4) poolReader.fetchDexPrice(pair)
        else dexRegistry.forPair(pair).fetchPrice(pair)
}

data class ExitViability(
    val exitDexPrice:         BigDecimal,
    val exitCexExpectedPrice: BigDecimal,
    val reverseSpreadPct:     BigDecimal,
    val estimatedExitPnl:     BigDecimal,
    val exitDirection:        TradeDirection,
)
