package com.uniswap.lab.engine.eth

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.InventorySnapshot
import com.uniswap.lab.monitor.CoinbasePriceFeed
import com.uniswap.lab.monitor.WatchlistMonitor
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Coordenador central da estratégia de arbitragem.
 *
 * Responsabilidade única: orquestrar o loop de avaliação a cada 500 ms.
 *
 *   evaluate()  →  [InventoryService] (saldos, bias, floor)
 *              →  [ExecutionService]  (preço DEX, validação, trade)
 *
 * Lógica financeira bruta → [InventoryService]
 * Lógica de execução on-chain → [ExecutionService]
 * Radar passivo → [com.uniswap.lab.monitor.WatchlistMonitor]
 */
@Service
class EthArbEngine(
    private val inventory: InventoryService,
    private val execution: ExecutionService,
    private val priceFeed: CoinbasePriceFeed,
    private val metrics:   ArbitrageMetrics,
    private val objectMapper: ObjectMapper,
    @Value("\${arbitrage.inventory.rebalance.enabled:false}")
    private val rebalanceEnabled: Boolean,
    @Value("\${arbitrage.strategy.buy-enabled:true}")
    private val buyEnabled: Boolean,
    @Value("\${arbitrage.max-consecutive-reverts:5}")
    private val maxReverts: Int,
    @Value("\${arbitrage.cooldown-minutes:5}")
    private val cooldownMinutes: Long,
) {
    private val log = LoggerFactory.getLogger(EthArbEngine::class.java)

    @Volatile private var startupComplete    = false
    @Volatile private var lastTradeTime     = 0L
    @Volatile private var lastSkipLogTime   = 0L
    @Volatile private var lastStatusLogTime = 0L
    @Volatile private var consecutiveReverts = 0
    @Volatile private var cooldownUntil      = 0L

    companion object {
        private val GAS_PRICE = BigInteger.valueOf(100_000_000L) // 0.1 gwei
        // Gas estimado para Uniswap V4 swap no Base L2 (~150k-200k real; 200k conservador).
        // Usado apenas para cálculo de custo no dynamic floor — o GAS_LIMIT de envio
        // real fica em ExecutionService (2M, com reembolso do não-utilizado).
        private val GAS_LIMIT = BigInteger.valueOf(200_000L)
        private val WEI_PER_ETH = BigDecimal("1e18")
        private val HUNDRED     = BigDecimal("100")

        // ── Custo da pool de execução ────────────────────────────────────────
        private val POOL_FEE_PCT      = BigDecimal("0.0030")   // 0.3%
        private val GAS_PROFIT_MARGIN = BigDecimal("1.0")      // cobrir exatamente o gás (modo teste)

        // ── Dimensionamento de trades ────────────────────────────────────────
        private val MIN_USDC_TO_BUY   = BigDecimal("10.00")    // USDC mínimo para abrir um BUY

        // ── Modo de Reabastecimento ──────────────────────────────────────────
        // Abaixo de GAS_RESERVE_CRITICAL o bot entra em modo de reabastecimento:
        //   BUY é executado com critérios relaxados para recuperar ETH;
        //   SELL é bloqueado a menos que o lucro supere GAS_RESERVE_SELL_MASSIVE × gás.
        // Alinhado com MIN_GAS_RESERVE do ExecutionService (0.01 ETH) para consistência.
        private val GAS_RESERVE_CRITICAL     = BigDecimal("0.010")  // ETH — alinhado com MIN_GAS_RESERVE
        private val GAS_RESERVE_SELL_MASSIVE = BigDecimal("10")     // lucro necessário para SELL crítico

        // ── Estimativa de impacto de preço para filtro de P&L ───────────────
        // Custo adicional de execução além do pool fee (0.3%) já contabilizado.
        // O sqrtPriceLimit real usa slippageBps do perfil.
        private val PRICE_IMPACT_EST_PCT = BigDecimal("0.0005")  // 0.05% (5 bps) price impact estimate

        // ── Throttles ────────────────────────────────────────────────────────
        private const val COOLDOWN_MS            = 10_000L   // 10 s após qualquer trade
        private const val SKIP_LOG_INTERVAL_MS   = 5_000L    // throttle de logs SKIP[MARGIN]
        private const val STATUS_LOG_INTERVAL_MS = 600_000L  // throttle de log de espera
    }

    // ─── Startup ──────────────────────────────────────────────────────────────

    @EventListener(ApplicationReadyEvent::class)
    fun performStartupRebalance() {
        // ── Startup Routine: aprovações + resgate antes de operar ─────────────
        val watchlistTokens = WatchlistMonitor.WATCHLIST.map { it.ticker to it.tokenAddr }
        val initSuccess = execution.initializeStartupRoutine(watchlistTokens)

        val strategySettings = inventory.getCurrentSettings()
        val profileId        = inventory.getCurrentProfileId().uppercase()
        val sizePct          = strategySettings.tradeSizeFactor.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP)
        val minProfit        = strategySettings.minNetProfitUsd.setScale(2, RoundingMode.HALF_UP)
        val slippageBps      = strategySettings.slippageBps
        log.info(
            "[STRATEGY] Iniciando em modo {} (Size: {}%, MinProfit: \${}, Slippage: {} bps)",
            profileId, sizePct.toPlainString(), minProfit.toPlainString(), slippageBps,
        )

        try {
            val eth  = inventory.getEthBalance()
            val usdc = inventory.getUsdcBalance()
            var price: BigDecimal? = null
            for (attempt in 1..5) {
                price = priceFeed.getLatestPrice()
                if (price != null) break
                Thread.sleep(1_000)
            }
            if (price != null && price > BigDecimal.ZERO) {
                val totalEth = eth.add(usdc.divide(price, 8, RoundingMode.HALF_UP))
                    .setScale(8, RoundingMode.HALF_UP)
                metrics.setInitialTotalEth(totalEth)
                log.info(
                    "[DELTA] Patrimônio inicial — {} ETH  ({} ETH + {} USDC @ {} USD/ETH)",
                    totalEth.toPlainString(),
                    eth.setScale(6, RoundingMode.HALF_UP),
                    usdc.setScale(2, RoundingMode.HALF_UP),
                    price.setScale(2, RoundingMode.HALF_UP),
                )
            } else {
                log.warn("[DELTA] Preço CEX indisponível no startup — fallback via updatePortfolioMetrics em 60 s.")
            }
        } catch (ex: Exception) {
            log.warn("[DELTA] Falha ao capturar patrimônio inicial: {}", ex.message)
        }

        if (!rebalanceEnabled) {
            log.info("[STARTUP] ⚖️ Rebalanceamento automático desativado via flag. Pulando para o loop de arbitragem.")
        } else {
            try {
                val action = inventory.checkAndCalculateStartupRebalance()
                if (action.required) {
                    log.info("[STARTUP-REBALANCE] ⚖️ Carteira detectada com desvio crítico. Ajustando posição para {}% ETH / {}% USDC antes de iniciar o motor.", inventory.targetEthPct.multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP), (BigDecimal.ONE.subtract(inventory.targetEthPct)).multiply(HUNDRED).setScale(0, RoundingMode.HALF_UP))
                    val dexPrice = execution.fetchDexPrice() ?: priceFeed.getLatestPrice()

                    if (dexPrice != null && dexPrice > BigDecimal.ZERO) {
                        val side = if (action.tokenIn == "USDC") "BUY" else "SELL"
                        var amountEth = if (side == "BUY") {
                            action.amountIn.divide(dexPrice, 18, RoundingMode.HALF_UP)
                        } else {
                            action.amountIn
                        }

                        if (action.tokenIn == "USDC") {
                            log.info("[STARTUP] Tentando rebalancear {} USDC por ETH com 5% de slippage tolerada.", action.amountIn)
                        } else {
                            log.info("[STARTUP] Tentando rebalancear {} ETH por USDC com 5% de slippage tolerada.", action.amountIn)
                        }

                        var success = execution.executeTrade(
                            side = side,
                            amount = amountEth,
                            dexPrice = dexPrice,
                            slippageOverrideBps = 500
                        )

                        if (!success) {
                            log.warn("[STARTUP-REBALANCE] ⚠ Falha na primeira tentativa. Reduzindo volume pela metade e tentando novamente.")
                            amountEth = amountEth.divide(java.math.BigDecimal("2"), 18, java.math.RoundingMode.HALF_UP)
                            success = execution.executeTrade(
                                side = side,
                                amount = amountEth,
                                dexPrice = dexPrice,
                                slippageOverrideBps = 500
                            )
                            if (!success) {
                                log.error("[LIQUIDITY] Pool V4 pode estar sem liquidez suficiente para este volume. Rebalanceamento inicial falhou.")
                            }
                        }
                    } else {
                        log.warn("[STARTUP-REBALANCE] ⚠ Preço DEX indisponível. Rebalanceamento inicial abortado.")
                    }
                }
            } catch (ex: Exception) {
                log.error("[STARTUP-REBALANCE] ⚠️ Falha técnica no swap de equilíbrio. Prosseguindo para operação normal para não perder oportunidades de mercado.", ex)
            }
        }

        // ── Libera o motor apenas DEPOIS que a rotina/rebalance terminar ──────
        startupComplete = initSuccess
        inventory.updatePortfolioMetrics()
    }

    // ─── Main loop (500 ms) ───────────────────────────────────────────────────

    @Scheduled(fixedDelay = 500)
    fun evaluate() {
        if (!startupComplete) return

        val now = System.currentTimeMillis()
        if (now < cooldownUntil) {
            log.info(
                "[IDLE] Em cooldown até {} (faltam {} ms para reativar o motor).",
                cooldownUntil, cooldownUntil - now,
            )
            return
        }

        // cycleStart: usado apenas para o throttle de cooldown entre trades
        val cycleStart = now
        if (cycleStart - lastTradeTime < COOLDOWN_MS) return

        // ── 1. Saldo ETH e modo de reabastecimento ────────────────────────────
        // withRetry retorna null em falha de RPC — encerra o ciclo sem log de erro extra.
        // Não há checkConnectivity() separado: evita RPC duplo a cada 500 ms.
        val ethBalance   = execution.withRetry("getEthBalance") { inventory.getEthBalance() } ?: return
        val inRefuelMode = ethBalance < GAS_RESERVE_CRITICAL

        // ── 2. Preços CEX e DEX ───────────────────────────────────────────────
        val cexPrice = priceFeed.getLatestPrice() ?: return

        // start: capturado DEPOIS de ter o preço CEX (in-memory) e ANTES do RPC de DEX.
        // Mede o tempo real de decisão: DEX fetch + cálculos → evita latência negativa
        // causada por drift de NTP no WSL2 entre o início do ciclo e o cálculo final.
        val start    = System.currentTimeMillis()
        val dexPrice = execution.withRetry("fetchDexPrice") { execution.fetchDexPrice() } ?: return

        val spread = cexPrice.subtract(dexPrice).abs()
            .divide(cexPrice, 8, RoundingMode.HALF_UP)
        val side   = if (cexPrice > dexPrice) "BUY" else "SELL"

        // ── 3. Pré-filtro de inventário ───────────────────────────────────────
        // Aborta silenciosamente se não houver saldo suficiente para o lado esperado.
        val strategySettings = inventory.getCurrentSettings()
        val walletUsdc: BigDecimal
        val tradeSizeEth: BigDecimal
        if (side == "SELL") {
            walletUsdc = BigDecimal.ZERO
            if (ethBalance <= GAS_RESERVE_CRITICAL) {
                logStatusIfDue("USDC")
                return
            }
            val usableEth = ethBalance.subtract(GAS_RESERVE_CRITICAL).max(BigDecimal.ZERO)
            tradeSizeEth  = usableEth.multiply(strategySettings.tradeSizeFactor).setScale(18, RoundingMode.DOWN)
        } else {
            val usdcBal = execution.withRetry("getUsdcBalance") { inventory.getUsdcBalance() } ?: return
            if (usdcBal < MIN_USDC_TO_BUY) {
                logStatusIfDue("ETH")
                return
            }
            walletUsdc   = usdcBal
            tradeSizeEth = if (dexPrice > BigDecimal.ZERO)
                walletUsdc.multiply(strategySettings.tradeSizeFactor).divide(dexPrice, 18, RoundingMode.DOWN)
            else BigDecimal.ZERO
        }

        // ── 4. Snapshot pré-trade (zero RPCs extras para BUY; 1 para SELL) ───
        // Passa ao ExecutionService para calcular o Delta Real sem novas chamadas RPC.
        val usdcForSnapshot: BigDecimal = when {
            side == "BUY"              -> walletUsdc  // já lido no pré-filtro
            cexPrice > BigDecimal.ZERO -> try { inventory.getUsdcBalance() } catch (e: Exception) { BigDecimal.ZERO }
            else                       -> BigDecimal.ZERO
        }
        val preTradeSnapshot: InventorySnapshot? = inventory.snapshot(ethBalance, usdcForSnapshot)

        // ── 5. Custos base ────────────────────────────────────────────────────
        val tradeSizeUsd = tradeSizeEth.multiply(cexPrice).setScale(4, RoundingMode.HALF_UP)
        val gasCostWei   = BigDecimal(GAS_LIMIT.multiply(GAS_PRICE))
        val gasCostUsd   = gasCostWei
            .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            .multiply(cexPrice)
            .setScale(4, RoundingMode.HALF_UP)
        val poolFeeUsd   = POOL_FEE_PCT.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val gasCostMin   = gasCostUsd.multiply(GAS_PROFIT_MARGIN).setScale(4, RoundingMode.HALF_UP)

        // ── 6. Dynamic Floor + Inventory Bias ─────────────────────────────────
        // dynamicFloor garante MIN_NET_PROFIT_USD ($0.20) por trade.
        // biasTargetSpread ajusta o alvo por composição do portfólio.
        // effectiveMinSpread = max(biasTarget, dynamicFloor): bias relaxa, floor nunca cede.
        val dynamicFloor = inventory.calculateDynamicMinSpread(tradeSizeUsd, gasCostUsd, poolFeeUsd)
        val ethPct       = inventory.lastKnownEthPct
        val biasTargetSpread = when {
            ethPct > InventoryService.BIAS_ETH_THRESHOLD && side == "BUY"  -> dynamicFloor
            ethPct > InventoryService.BIAS_ETH_THRESHOLD && side == "SELL" -> InventoryService.BIAS_SELL_SPREAD
            else -> InventoryService.MIN_SPREAD_PCT
        }
        val effectiveMinSpread = biasTargetSpread.max(dynamicFloor)

        // ── 7. Filtro de spread ───────────────────────────────────────────────
        if (spread <= effectiveMinSpread) {
            if (inRefuelMode && side == "BUY") {
                log.warn(
                    "[REFUEL] Spread {}% abaixo do piso dinâmico ({}%) — executando BUY para recompor ETH ({} ETH)",
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    effectiveMinSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    ethBalance.setScale(6, RoundingMode.HALF_UP),
                )
            } else {
                return
            }
        }

        val profitUsd      = spread.multiply(cexPrice).multiply(tradeSizeEth)
            .setScale(4, RoundingMode.HALF_UP)
        val priceImpactUsd = PRICE_IMPACT_EST_PCT.multiply(tradeSizeUsd)
            .setScale(4, RoundingMode.HALF_UP)
        val netProfitUsd   = profitUsd
            .subtract(poolFeeUsd)
            .subtract(gasCostUsd)
            .subtract(priceImpactUsd)
            .setScale(4, RoundingMode.HALF_UP)
        val minNetProfitUsd = strategySettings.minNetProfitUsd

        // ── 8. Filtro de lucro líquido unificado (pool fee + gás + impacto de preço) ─
        if (netProfitUsd < minNetProfitUsd) {
            if (inRefuelMode && side == "BUY") {
                log.warn(
                    "[REFUEL] BUY abaixo do lucro mínimo — ETH crítico ({} ETH)  " +
                    "spread={}%  bruto=\${}  líq=\${}  pool=\${}  gás=\${}",
                    ethBalance.setScale(6, RoundingMode.HALF_UP),
                    spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                    profitUsd, netProfitUsd, poolFeeUsd, gasCostUsd,
                )
            } else {
                logSkipMargin(side, spread, profitUsd, poolFeeUsd.add(gasCostUsd), netProfitUsd,
                    priceImpactUsd, tradeSizeEth, ethBalance, walletUsdc, dexPrice, cexPrice)
                return
            }
        }

        val latencyMs = System.currentTimeMillis() - start

        // ── 9. Modo de Reabastecimento: bloqueia SELL crítico ─────────────────
        if (inRefuelMode && side == "SELL") {
            val massiveThreshold = gasCostMin.multiply(GAS_RESERVE_SELL_MASSIVE)
            if (profitUsd < massiveThreshold) {
                log.warn(
                    "[REFUEL] SELL bloqueado — ETH crítico ({} ETH). " +
                    "Aguardando BUY para recompor reserva. (lucro \${} < limiar \${})",
                    ethBalance.setScale(6, RoundingMode.HALF_UP),
                    profitUsd, massiveThreshold,
                )
                return
            }
            log.warn("[REFUEL] SELL permitido — lucro massivo (\${} ≥ \${})", profitUsd, massiveThreshold)
        }

        // ── 10. Filtro de estratégia (buyEnabled) ─────────────────────────────
        // EXCEÇÃO: inRefuelMode tem soberania sobre buyEnabled — Gas Tank é prioridade.
        if (side == "BUY" && !buyEnabled) {
            if (inRefuelMode) {
                log.warn(
                    "[REFUEL] Flag buyEnabled ignorada — Gas Tank crítico ({} ETH). BUY forçado para recompor reserva.",
                    ethBalance.setScale(6, RoundingMode.HALF_UP),
                )
            } else {
                log.debug("[STRATEGY] Ignorando oportunidade de BUY por configuração")
                return
            }
        }

        metrics.recordTrade(latencyMs)
        
        val arbiLogEvent = TradeEvent(
            event = "EVALUATION_SUCCESS",
            stage = "STRATEGY",
            pair = "ETH/USDC",
            side = side,
            sizeEth = tradeSizeEth.setScale(6, RoundingMode.HALF_UP).toPlainString(),
            metrics = TradeMetrics(
                grossProfitUsd = profitUsd.toPlainString(),
                gasCostUsd = gasCostUsd.toPlainString(),
                netProfitUsd = netProfitUsd.toPlainString(),
                latencyMs = latencyMs
            ),
            context = TradeContext(
                wallet = "Bot", // Omitted here since engine doesn't have wallet addr readily available
                ethBalanceBefore = ethBalance.toPlainString(),
                usdcBalanceBefore = walletUsdc.toPlainString(),
                usdcAllowance = "N/A",
                dexPrice = dexPrice.toPlainString(),
                poolFee = 3000,
                poolTickSpacing = 60
            )
        )
        log.info(objectMapper.writeValueAsString(arbiLogEvent))

        // ── 11. Validação de saldo pré-trade → execução ───────────────────────
        if (side == "BUY") {
            val requiredUsdc = tradeSizeEth.multiply(dexPrice).multiply(java.math.BigDecimal("1.01")).setScale(2, RoundingMode.UP)
            log.debug("[DEBUG] Saldo USDC lido da carteira: {} | Necessário estimado para o trade: {}", walletUsdc.setScale(6, RoundingMode.HALF_UP).toPlainString(), requiredUsdc.toPlainString())
        }
        
        // Passa saldos já lidos para evitar RPCs redundantes em checkTradeBalance.
        if (!execution.checkTradeBalance(
                side          = side,
                amount        = tradeSizeEth,
                dexPrice      = dexPrice,
                ethBalance    = ethBalance,
                preloadedUsdc = if (side == "BUY") walletUsdc else null,
            )
        ) return

        // ── 12. Re-validação de spread com preço DEX fresco (Guard pré-assinatura) ──
        val freshDexPrice = execution.withRetry("fetchDexPrice.guard") { execution.fetchDexPrice() }
        if (freshDexPrice == null) {
            log.warn("[GUARD] Re-validação cancelada — DEX price indisponível.")
            return
        }
        val freshSpread = cexPrice.subtract(freshDexPrice).abs()
            .divide(cexPrice, 8, RoundingMode.HALF_UP)
        val freshSide = if (cexPrice > freshDexPrice) "BUY" else "SELL"
        if (freshSide != side || freshSpread <= effectiveMinSpread) {
            log.warn(
                "[GUARD] Spread expirou: eval={}% → fresh={}% (min={}%)  dexEval={} dexFresh={}",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                freshSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                effectiveMinSpread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP),
                dexPrice.toPlainString(), freshDexPrice.toPlainString()
            )
            return
        }

        // Marca cooldown ANTES do envio — evita spam mesmo em caso de falha
        lastTradeTime = System.currentTimeMillis()

        val expectedMetrics = TradeMetrics(
            grossProfitUsd = profitUsd.toPlainString(),
            gasCostUsd = gasCostUsd.toPlainString(),
            netProfitUsd = netProfitUsd.toPlainString(),
            latencyMs = latencyMs
        )

        val success = try {
            execution.executeTrade(
                side             = side,
                amount           = tradeSizeEth,
                dexPrice         = freshDexPrice,
                preTradeSnapshot = preTradeSnapshot,
                expectedMetrics  = expectedMetrics
            )
        } catch (e: Exception) {
            val errorEvent = TradeEvent(
                event = "TRADE_REVERT",
                stage = "DISPATCH",
                pair = "ETH/USDC",
                side = side,
                sizeEth = tradeSizeEth.toPlainString(),
                error = TradeError(
                    reason = e.message ?: "Unknown Error"
                )
            )
            log.error(objectMapper.writeValueAsString(errorEvent))
            false
        }

        if (success) {
            if (consecutiveReverts > 0) {
                log.info(
                    "[KILL-SWITCH] Resetando contador de reverts consecutivos ({} → 0) após trade bem-sucedido.",
                    consecutiveReverts,
                )
            }
            consecutiveReverts = 0
        } else {
            consecutiveReverts += 1

            if (consecutiveReverts >= 3 && consecutiveReverts < maxReverts) {
                val profileId = inventory.getCurrentProfileId().uppercase()
                log.warn(
                    "[KILL-SWITCH] {} falhas consecutivas de execução detectadas (perfil={}). " +
                    "Verifique o slippage no application.yml.",
                    consecutiveReverts, profileId,
                )
            }

            if (consecutiveReverts >= maxReverts) {
                val nowMs = System.currentTimeMillis()
                cooldownUntil = nowMs + cooldownMinutes * 60_000L
                log.warn(
                    "[WARN] ❄️ COOLDOWN: {} reverts atingidos. Pausando execuções por {} minutos para estabilização.",
                    consecutiveReverts,
                    cooldownMinutes,
                )
                consecutiveReverts = 0
            }
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Fallback defensivo para uso em caminhos de log, caso o binding de configuração
     * ainda não esteja disponível. Reutiliza [InventoryService.getCurrentSettings].
     */
    private fun getCurrentSettingsSafe(): com.uniswap.lab.core.config.ArbitrageProfileConfig.ProfileSettings =
        try {
            inventory.getCurrentSettings()
        } catch (_: Exception) {
            com.uniswap.lab.core.config.ArbitrageProfileConfig.ProfileSettings()
        }

    /** Emite "[STATUS] Aguardando sinal de X para operar" no máximo 1× a cada 10 min. */
    private fun logStatusIfDue(assetHeld: String) {
        val now = System.currentTimeMillis()
        if (now - lastStatusLogTime < STATUS_LOG_INTERVAL_MS) return
        lastStatusLogTime = now
        log.info("[STATUS] Aguardando sinal de {} para operar", assetHeld)
    }

    /** Log throttleado de SKIP[MARGIN] — no máximo 1× a cada 5 s. */
    private fun logSkipMargin(
        side:           String,
        spread:         BigDecimal,
        profitUsd:      BigDecimal,
        totalCostUsd:   BigDecimal,
        netProfitUsd:   BigDecimal,
        priceImpactUsd: BigDecimal,
        tradeSizeEth:   BigDecimal,
        ethBalance:     BigDecimal,
        walletUsdc:     BigDecimal,
        dexPrice:       BigDecimal,
        cexPrice:       BigDecimal,
    ) {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSkipLogTime < SKIP_LOG_INTERVAL_MS) return
        lastSkipLogTime = nowMs

        val spreadUsdPerEth = spread.multiply(cexPrice)
        val requiredSize    = if (spreadUsdPerEth > BigDecimal.ZERO)
            totalCostUsd.divide(spreadUsdPerEth, 6, RoundingMode.UP) else null
        val slipTag = if (netProfitUsd <= BigDecimal.ZERO) "  ⚠SLIP<0" else ""

        if (side == "SELL") {
            log.warn(
                "SKIP[MARGIN]  spread={}%  bruto=\${} ≤ custo(gás+pool)=\${}{}  " +
                "│ impacto(0.05%)≈\${} líq=\${}  " +
                "│ precisa={} ETH | disp={} ETH (wallet={} ETH)",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP).toPlainString(),
                profitUsd.toPlainString(),
                totalCostUsd.toPlainString(),
                slipTag,
                priceImpactUsd.toPlainString(),
                netProfitUsd.toPlainString(),
                requiredSize?.toPlainString() ?: "∞",
                tradeSizeEth.setScale(6, RoundingMode.HALF_UP).toPlainString(),
                ethBalance.setScale(6, RoundingMode.HALF_UP).toPlainString(),
            )
        } else {
            val requiredUsdc = requiredSize?.multiply(dexPrice)?.setScale(2, RoundingMode.HALF_UP)
            val currentSettings = getCurrentSettingsSafe()
            val dispUsdc       = walletUsdc.multiply(currentSettings.tradeSizeFactor).setScale(2, RoundingMode.HALF_UP)
            log.warn(
                "SKIP[MARGIN]  spread={}%  bruto=\${} ≤ custo(gás+pool)=\${}{}  " +
                "│ impacto(0.05%)≈\${} líq=\${}  " +
                "│ precisa={} USDC | disp={} USDC (wallet={} USDC)",
                spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP).toPlainString(),
                profitUsd.toPlainString(),
                totalCostUsd.toPlainString(),
                slipTag,
                priceImpactUsd.toPlainString(),
                netProfitUsd.toPlainString(),
                requiredUsdc?.toPlainString() ?: "∞",
                dispUsdc.toPlainString(),
                walletUsdc.setScale(2, RoundingMode.HALF_UP).toPlainString(),
            )
        }
    }
}
