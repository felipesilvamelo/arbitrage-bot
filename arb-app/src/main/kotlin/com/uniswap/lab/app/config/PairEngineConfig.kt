package com.uniswap.lab.app.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.uniswap.lab.core.config.PairArbitrageProperties
import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.HedgedExecutionService
import com.uniswap.lab.core.engine.PairInventoryService
import com.uniswap.lab.core.engine.SharedUsdcReserve
import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramService
import com.uniswap.lab.engine.eth.ArbEngine
import com.uniswap.lab.monitor.CoinbasePriceFeed
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Factory de engines para pares alternativos (altcoins).
 *
 * Lê a lista de pares do YAML via [PairArbitrageProperties] e, para cada par
 * com `enabled: true`, cria um [ArbEngine] e agenda seu loop de avaliação
 * num pool de threads dedicado.
 *
 * Arquitetura de scheduling:
 *  - Um ScheduledExecutorService com N threads (N = pares ativos)
 *  - Cada engine roda em sua thread dedicada (sem contenção de threads)
 *  - O par ETH/USDC continua no @Scheduled do EthArbEngine (Spring thread pool)
 *
 * Aprovações no startup:
 *  - Garantidas via [WalletManager.ensureStartupApprovalsForTokens] com a lista
 *    completa de tokens dos pares configurados (habilitados ou não)
 *
 * Toggle de par (application.yml):
 *  - `enabled: false` → engine não criado, zero threads/RPC/overhead
 *  - `enabled: true`  → engine criado e agendado imediatamente
 */
@Configuration
class PairEngineConfig(
    private val pairProps:    PairArbitrageProperties,
    private val execution:    ExecutionService,
    private val hedged:       HedgedExecutionService,
    private val cexInventory: CexInventoryService,
    private val priceFeed:    CoinbasePriceFeed,
    private val metrics:      ArbitrageMetrics,
    private val telegram:     TelegramService,
    private val objectMapper: ObjectMapper,
    private val wallet:       WalletManager,
    private val profileConfig: ArbitrageProfileConfig,
    @Value("\${arbitrage.max-consecutive-reverts:5}")
    private val maxReverts: Int,
    @Value("\${arbitrage.cooldown-minutes:5}")
    private val cooldownMin: Long,
    @Value("\${coinbase.taker-fee-pct:0.006}")
    private val cexTakerFeePct: java.math.BigDecimal,
    @Value("\${arbitrage.cooldown-between-trades-ms:3000}")
    private val cooldownBetweenTradesMs: Long,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double,
) {
    private val log = LoggerFactory.getLogger(PairEngineConfig::class.java)

    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null
    private val scheduledFutures = mutableListOf<ScheduledFuture<*>>()

    /**
     * Pool compartilhado de USDC entre todos os engines de pares ativos.
     * Singleton: um único bean compartilhado para controle atômico de saldo.
     */
    @Bean
    fun sharedUsdcReserve(): SharedUsdcReserve = SharedUsdcReserve()

    /**
     * Cria e agenda todos os engines ativos.
     *
     * Chamado após o contexto Spring estar completamente inicializado.
     * Se não houver pares ativos no YAML, retorna lista vazia (sem overhead).
     */
    @Bean
    fun altArbEngines(sharedUsdc: SharedUsdcReserve): List<ArbEngine> {
        val activePairs = pairProps.activePairs()

        if (activePairs.isEmpty()) {
            log.info("[MULTI-PAR] Nenhum par alternativo ativo. " +
                "Para ativar, defina 'enabled: true' em arbitrage.multi-pair.pairs no YAML.")
            return emptyList()
        }

        log.info("[MULTI-PAR] {} par(es) ativo(s): {}",
            activePairs.size, activePairs.map { it.id })

        // Aprovações para os tokens dos pares ativos (incluindo desabilitados
        // para que a carteira já esteja aprovada quando ativados)
        ensureApprovalsForConfiguredPairs(sharedUsdc)

        // Pool de threads: 1 thread por par ativo (sem contenção)
        var threadIdx = 0
        scheduler = Executors.newScheduledThreadPool(activePairs.size) { r ->
            val pairId = activePairs.getOrNull(threadIdx++)?.id ?: "unknown"
            Thread(r, "alt-arb-$pairId").also { it.isDaemon = true }
        }

        return activePairs.map { pair ->
            val pairInventory = PairInventoryService(
                pair          = pair,
                wallet        = wallet,
                priceFeed     = priceFeed as PriceFeed,
                profileConfig = profileConfig,
                sharedUsdc    = sharedUsdc,
            )

            val engine = ArbEngine(
                pair           = pair,
                execution      = execution,
                hedged         = hedged,
                pairInventory  = pairInventory,
                cexInventory   = cexInventory,
                priceFeed      = priceFeed,
                metrics        = metrics,
                telegram       = telegram,
                objectMapper   = objectMapper,
                maxReverts              = maxReverts,
                cooldownMin             = cooldownMin,
                cexTakerFeePct          = cexTakerFeePct,
                cooldownBetweenTradesMs = cooldownBetweenTradesMs,
                gasPriceGwei            = gasPriceGwei,
            )

            val future = scheduler!!.scheduleWithFixedDelay(
                { runEngine(engine) },
                pair.tickIntervalMs,  // delay inicial = 1 tick (aguarda startup ETH)
                pair.tickIntervalMs,
                TimeUnit.MILLISECONDS,
            )
            scheduledFutures.add(future)
            log.info("[MULTI-PAR] Engine {} agendado (tick: {} ms)", pair.id, pair.tickIntervalMs)
            engine
        }
    }

    @PreDestroy
    fun shutdown() {
        scheduledFutures.forEach { it.cancel(false) }
        scheduler?.shutdown()
        log.info("[MULTI-PAR] Engines alternativos encerrados.")
    }

    // ─── Private helpers ──────────────────────────────────────────────────────

    /**
     * Wrapper de execução do engine: captura exceções não tratadas para
     * evitar que o scheduler cancele o agendamento por erro inesperado.
     */
    private fun runEngine(engine: ArbEngine) {
        try {
            engine.evaluate()
        } catch (e: Exception) {
            log.error("[MULTI-PAR][{}] Exceção não tratada no evaluate(): {}",
                engine.pair.id, e.message, e)
        }
    }

    /**
     * Garante aprovação MAX_UINT256 dos tokens base de todos os pares configurados.
     * Executado no startup, antes do primeiro tick de qualquer engine.
     */
    private fun ensureApprovalsForConfiguredPairs(sharedUsdc: SharedUsdcReserve) {
        val allPairs = pairProps.allConfiguredPairs()
        if (allPairs.isEmpty()) return

        // Popula o cache inicial de USDC no SharedUsdcReserve
        try {
            sharedUsdc.fetchFreshBalance(wallet)
            log.info("[MULTI-PAR] USDC compartilhado inicializado: {} USDC",
                sharedUsdc.currentBalance().setScale(2, java.math.RoundingMode.HALF_UP))
        } catch (e: Exception) {
            log.warn("[MULTI-PAR] Falha ao inicializar saldo USDC compartilhado: {}", e.message)
        }

        // Tokens base de pares ativos (exceto ETH nativo — não precisa de approve)
        val tokensToApprove = allPairs
            .filter { it.enabled && !it.baseIsNativeEth }
            .map { it.baseToken.symbol to it.baseToken.address }
            .distinctBy { it.second }

        if (tokensToApprove.isEmpty()) return

        log.info("[MULTI-PAR] Verificando aprovações para tokens: {}",
            tokensToApprove.map { it.first })
        wallet.ensureStartupApprovalsForTokens(tokensToApprove)
    }
}
