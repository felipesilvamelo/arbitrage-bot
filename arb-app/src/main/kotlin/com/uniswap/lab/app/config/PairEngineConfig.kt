package com.uniswap.lab.app.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.BinanceTradeClient
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.config.UniswapV3Properties
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.cex.PerpMarginService
import com.uniswap.lab.engine.AltArbEngine
import com.uniswap.lab.engine.ArbEngine
import com.uniswap.lab.engine.BaseArbEngine
import com.uniswap.lab.engine.PerpArbEngine
import com.uniswap.lab.engine.SessionPnlAggregator
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.core.event.NewPairDiscoveredEvent
import com.uniswap.lab.monitor.BinanceOrderBookFeed
import com.uniswap.lab.monitor.OkxOrderBookFeed
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import com.uniswap.lab.cex.OkxTradeClient
import jakarta.annotation.PreDestroy
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.context.event.EventListener
import java.util.concurrent.atomic.AtomicBoolean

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
 *  - Cada par ativo recebe uma thread dedicada neste pool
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
@EnableConfigurationProperties(ExchangeProperties::class)
class PairEngineConfig(
    private val pairProps:      PairConfigProvider,
    private val execution:      ExecutionService,
    private val poolReader:     PoolStateReader,
    private val dexRegistry:    DexAdapterRegistry,
    private val hedged:         HedgedExecutionService,
    private val cexInventory:   CexInventoryService,
    private val priceFeed:      OkxPriceFeed,
    private val dexFeed:        UniswapDexPriceFeed,
    private val orderBookFeed:  OkxOrderBookFeed,
    private val metrics:        ArbitrageMetrics,
    private val telegram:       TelegramNotifier,
    private val objectMapper:   ObjectMapper,
    private val wallet:         WalletManager,
    private val defaults:       ArbitrageDefaults,
    private val loggingConfig:  ArbitrageLoggingConfig,
    @Lazy private val cexFeeProvider: CexFeeProvider,
    private val okxTradeClient: OkxTradeClient,
    private val exchangeProperties: ExchangeProperties,
    @Lazy private val fundingRateService: CexFundingRateService,
    private val exitProps: ExitEngineProperties,
    private val gasPriceOracle: GasPriceOracle,
    private val toggleService: TradingModeToggleService,
    /** Serviço de validação de margem PERP — injetado nos engines PerpArbEngine. */
    private val perpMarginService: PerpMarginService,
    /** Propriedades do adapter Uniswap V3 — sempre presente mesmo quando v3.enabled=false. */
    private val v3Props: UniswapV3Properties,
    @Value("\${arbitrage.max-consecutive-reverts:5}")
    private val maxReverts: Int,
    @Value("\${arbitrage.cooldown-minutes:5}")
    private val cooldownMin: Long,
    @Value("\${arbitrage.cooldown-between-trades-ms:3000}")
    private val cooldownBetweenTradesMs: Long,
    @Value("\${blockchain.gas-price-gwei:0.1}")
    private val gasPriceGwei: Double,
) {
    private val log = LoggerFactory.getLogger(PairEngineConfig::class.java)

    /**
     * Gate de pre-flight: engine loops só executam após todos os [ApplicationRunner]s
     * completarem (incluindo [com.uniswap.lab.core.startup.StartupHealthCheck]).
     *
     * [ApplicationReadyEvent] é publicado pelo Spring Boot após TODOS os ApplicationRunners
     * terminarem com sucesso. Se o StartupHealthCheck lançar (checks críticos falharam),
     * o evento nunca dispara e o bot não inicia — comportamento correto.
     */
    private val preflightDone = AtomicBoolean(false)

    @EventListener(ApplicationReadyEvent::class)
    fun onApplicationReady() {
        preflightDone.set(true)
        log.info("[MULTI-PAR] Pre-flight concluído — engines liberados para execução.")
    }

    private val schedulers = mutableListOf<ScheduledExecutorService>()
    private val scheduledFutures = mutableListOf<ScheduledFuture<*>>()

    /**
     * Referência mutável ao BinanceOrderBookFeed, populada em [altArbEngines] após
     * conhecer os símbolos ativos do banco. Referenciada como lambda no [cexClientRegistry]
     * para evitar dependência circular entre beans.
     */
    private var binanceBookFeedRef: BinanceOrderBookFeed? = null

    // ── Referências para hot-reload (populadas em altArbEngines) ──────────────
    /** Referência ao SharedUsdcReserve para criação de PairInventoryService em runtime. */
    @Volatile private var sharedUsdcRef: SharedUsdcReserve? = null
    /** Referência ao SessionPnlAggregator compartilhado entre todos os engines. */
    @Volatile private var pnlAggregatorRef: SessionPnlAggregator? = null
    /** Referência ao CexClientRegistry para validação de exchanges ativas. */
    @Volatile private var cexRegistryRef: CexClientRegistry? = null
    /** Referência ao BinanceTradeClient para hot-reload de símbolos PERP. */
    @Volatile private var binanceClientRef: BinanceTradeClient? = null
    /** Todos os símbolos Binance ativos — usado para reconectar o feed com novos símbolos. */
    private val trackedBinanceSymbols = CopyOnWriteArrayList<String>()

    /**
     * Pool compartilhado de USDC entre todos os engines de pares ativos.
     * Singleton: um único bean compartilhado para controle atômico de saldo.
     */
    @Bean
    fun sharedUsdcReserve(): SharedUsdcReserve = SharedUsdcReserve()

    /**
     * Agregador GLOBAL de P&L por sessão — compartilhado entre todos os ArbEngines.
     * Singleton: um único bean garante que o daily loss limit se aplica ao portfólio inteiro,
     * não por engine individual (resolvendo o bug onde 5 engines × $500 = $2.500 de drawdown).
     */
    @Bean
    fun sessionPnlAggregator(): SessionPnlAggregator =
        SessionPnlAggregator(exitProps.dailyLossLimitUsd)

    /**
     * Expõe o SessionPnlAggregator como GlobalKillSwitch para injeção no ExitEngineService (arb-core).
     * O módulo arb-core não depende de arb-engine, mas depende de arb-core onde a interface vive.
     */
    @Bean
    fun globalKillSwitch(aggregator: SessionPnlAggregator): com.uniswap.lab.core.risk.GlobalKillSwitch = aggregator

    /**
     * Expõe o [CexClientRegistry] como bean Spring para que serviços como [CexFeeProvider]
     * possam ser injetados sem depender de [altArbEngines].
     *
     * O book provider da Binance usa [binanceBookFeedRef] via lambda — a referência é nula
     * até que [altArbEngines] inicialize o feed (após conhecer os símbolos ativos do banco).
     * Chamadas ao book provider antes desse ponto retornam null (sem crash).
     */
    @Bean
    fun cexClientRegistry(binanceClient: BinanceTradeClient? = null): CexClientRegistry {
        val cexClientMap    = mutableMapOf<String, CexTradeClient>()
        val bookProviderMap = mutableMapOf<String, (String) -> OrderBookDepth?>()

        if (exchangeProperties.okx.enabled) {
            cexClientMap["OKX"]    = okxTradeClient
            bookProviderMap["OKX"] = { productId -> orderBookFeed.getOrderBook(productId) }
        }

        if (binanceClient != null) {
            cexClientMap["BINANCE"]    = binanceClient
            bookProviderMap["BINANCE"] = { productId -> binanceBookFeedRef?.getOrderBook(productId) }
        }

        log.info("[MULTI-PAR] CexClientRegistry criado com exchanges: {}", cexClientMap.keys)
        return CexClientRegistry(cexClientMap, bookProviderMap)
    }

    /**
     * Binance trade client — criado apenas quando [ExchangeProperties.binance.enabled] = true.
     * Instância única compartilhada por todos os pares que usam Binance como CEX secundária.
     */
    @Bean
    @ConditionalOnProperty("arbitrage.exchanges.binance.enabled", havingValue = "true")
    fun binanceTradeClient(): BinanceTradeClient {
        val cfg = exchangeProperties.binance
        require(cfg.apiKey.isNotBlank() && cfg.secretKey.isNotBlank()) {
            "BINANCE_API_KEY e BINANCE_SECRET_KEY são obrigatórios quando binance.enabled=true"
        }
        log.info("[MULTI-PAR] Binance habilitada — instanciando BinanceTradeClient")
        return BinanceTradeClient(cfg.apiKey, cfg.secretKey, objectMapper)
    }

    /**
     * Cria e agenda todos os engines ativos.
     *
     * Chamado após o contexto Spring estar completamente inicializado.
     * Se não houver pares ativos no YAML, retorna lista vazia (sem overhead).
     */
    @Bean
    fun altArbEngines(
        sharedUsdc: SharedUsdcReserve,
        binanceClient: BinanceTradeClient? = null,
        pnlAggregator: SessionPnlAggregator,
        cexRegistry: CexClientRegistry,
    ): List<BaseArbEngine> {
        val activePairs = pairProps.activePairs()

        // Registra todos os pares (ou lista vazia) e dispara a conexão WebSocket inicial.
        // Deve ocorrer antes do early-return para garantir que o feed DEX seja conectado
        // mesmo quando não há pares ativos (o feed DEX deve estar conectado antes do primeiro tick).
        dexFeed.registerPairs(activePairs)

        if (activePairs.isEmpty()) {
            log.info("[MULTI-PAR] Nenhum par ativo no banco. " +
                "Para ativar, defina enabled=true na tabela pair_configs.")
            return emptyList()
        }

        log.info("[MULTI-PAR] {} par(es) ativo(s): {}",
            activePairs.size, activePairs.map { it.id })

        // Aprovações para os tokens dos pares ativos (incluindo desabilitados
        // para que a carteira já esteja aprovada quando ativados)
        ensureApprovalsForConfiguredPairs(sharedUsdc)

        // Sincroniza SharedUsdcReserve com saldo real on-chain no startup.
        // Evita que o pool compartilhado inicie em zero e bloqueie o primeiro DEX_BUY
        // de cada par até o próximo refresh interno (que ocorreria apenas após o 1º trade).
        try {
            val freshUsdc = sharedUsdc.fetchFreshBalance(wallet)
            log.info("[MULTI-PAR] SharedUsdcReserve sincronizado no startup: \${}", freshUsdc.setScale(2, java.math.RoundingMode.HALF_UP))
        } catch (e: Exception) {
            log.warn("[MULTI-PAR] Falha ao sincronizar SharedUsdcReserve no startup: {}. " +
                "O saldo será populado após o primeiro refresh interno.", e.message)
        }

        // Valida que tradeSizeUsd (quando definido) é ≥ minQuoteToBuy do par
        activePairs.forEach { pair ->
            val fixedTradeUsd = pair.tradeSizeUsd  // val local necessária para smart cast entre módulos
            require(fixedTradeUsd == null || fixedTradeUsd >= pair.minQuoteToBuy) {
                "[MULTI-PAR][${pair.id}] trade-size-usd ($fixedTradeUsd) deve ser " +
                "≥ min-quote-to-buy (${pair.minQuoteToBuy})"
            }
        }

        // Valida que cada par ativo tem pool V4 real on-chain com fee tier correto
        validateActivePairPools(activePairs)

        // ── Inicializa o BinanceOrderBookFeed com os símbolos ativos do banco ────────
        // O CexClientRegistry já foi criado como @Bean (cexClientRegistry()). Aqui apenas
        // populamos a referência ao feed Binance — usada via lambda no book provider do registry.
        val binancePairs = activePairs.filter { pair ->
            pair.cexCandidates.any { it.exchangeId.uppercase() == "BINANCE" }
        }
        if (binancePairs.isNotEmpty() && binanceClient != null) {
            val symbols = binancePairs
                .flatMap { it.cexCandidates }
                .filter { it.exchangeId.uppercase() == "BINANCE" }
                .map { it.productId }
                .distinct()
            log.info("[MULTI-PAR] Iniciando BinanceOrderBookFeed para {}", symbols)
            trackedBinanceSymbols.addAll(symbols)
            binanceBookFeedRef = BinanceOrderBookFeed(symbols).also { it.connect() }

            // Registra símbolos PERP como Futures para roteamento correto de depth/ticker
            activePairs
                .flatMap { it.cexCandidates }
                .filter { it.exchangeId.uppercase() == "BINANCE" && it.tradeType == CexTradeType.PERP }
                .map { it.productId }
                .distinct()
                .forEach { symbol ->
                    binanceClient.registerFuturesSymbol(symbol)
                    log.info("[MULTI-PAR] Binance símbolo {} registrado como Futures", symbol)
                }
        }

        // Popula referências para hot-reload em runtime
        sharedUsdcRef    = sharedUsdc
        pnlAggregatorRef = pnlAggregator
        cexRegistryRef   = cexRegistry
        binanceClientRef = binanceClient

        log.info("[MULTI-PAR] CexClientRegistry ativo com exchanges: {}", cexRegistry.enabledExchangeIds())

        // Registra candidatos PERP no serviço de funding rate para polling a cada 60s
        activePairs.flatMap { it.cexCandidates }.forEach { candidate ->
            fundingRateService.registerPerpCandidate(candidate.exchangeId, candidate.productId, candidate.tradeType)
        }

        // Validação fail-fast: ao menos uma exchange ativa por par.
        // Falha no startup é preferível a operação silenciosa sem CEX.
        activePairs.forEach { pair ->
            val activeCandidates = pair.cexCandidates.filter { cexRegistry.isEnabled(it.exchangeId) }
            require(activeCandidates.isNotEmpty()) {
                "[MULTI-PAR][${pair.id}] Nenhuma exchange ativa. " +
                "Exchanges configuradas: ${pair.cexCandidates.map { it.exchangeId }}. " +
                "Habilite ao menos uma em arbitrage.exchanges.* no application.yml."
            }
        }

        return activePairs.map { pair ->
            val pairInventory = PairInventoryService(
                pair          = pair,
                wallet        = wallet,
                priceFeed     = priceFeed,
                defaults      = defaults,
                sharedUsdc    = sharedUsdc,
            )

            // Par com candidatos exclusivamente PERP: usa motor dedicado de derivativos.
            // A lógica PERP (funding rate, margem, posições abertas) fica isolada no PerpArbEngine,
            // eliminando os branches condicionais (if tradeType == PERP) do hot-path SPOT.
            val isPerpOnly = pair.cexCandidates.isNotEmpty() &&
                pair.cexCandidates.all { it.tradeType == CexTradeType.PERP }

            val engine = when {
                isPerpOnly -> {
                    log.info("[MULTI-PAR] Par {} configurado como PERP-only — instanciando PerpArbEngine", pair.id)
                    PerpArbEngine(
                        pair                       = pair,
                        execution                  = execution,
                        poolReader                 = poolReader,
                        dexRegistry                = dexRegistry,
                        hedged                     = hedged,
                        pairInventory              = pairInventory,
                        cexInventory               = cexInventory,
                        priceFeed                  = priceFeed,
                        dexFeed                    = dexFeed,
                        metrics                    = metrics,
                        telegram                   = telegram,
                        objectMapper               = objectMapper,
                        maxReverts                 = maxReverts,
                        cooldownMin                = cooldownMin,
                        cexFeeProvider             = cexFeeProvider,
                        cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                        gasPriceGwei               = gasPriceGwei,
                        loggingConfig              = loggingConfig,
                        cexRegistry                = cexRegistry,
                        fundingRateService         = fundingRateService,
                        dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                        maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                        gasPriceOracle             = gasPriceOracle,
                        sessionPnlAggregator       = pnlAggregator,
                        toggleService              = toggleService,
                        perpMarginService          = perpMarginService,
                    )
                }
                pair.baseIsNativeEth -> ArbEngine(
                    pair                       = pair,
                    execution                  = execution,
                    poolReader                 = poolReader,
                    dexRegistry                = dexRegistry,
                    hedged                     = hedged,
                    pairInventory              = pairInventory,
                    cexInventory               = cexInventory,
                    priceFeed                  = priceFeed,
                    dexFeed                    = dexFeed,
                    metrics                    = metrics,
                    telegram                   = telegram,
                    objectMapper               = objectMapper,
                    maxReverts                 = maxReverts,
                    cooldownMin                = cooldownMin,
                    cexFeeProvider             = cexFeeProvider,
                    cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                    gasPriceGwei               = gasPriceGwei,
                    loggingConfig              = loggingConfig,
                    cexRegistry                = cexRegistry,
                    fundingRateService         = fundingRateService,
                    dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                    maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                    gasPriceOracle             = gasPriceOracle,
                    sessionPnlAggregator       = pnlAggregator,
                    toggleService              = toggleService,
                )
                else -> AltArbEngine(
                    pair                       = pair,
                    execution                  = execution,
                    poolReader                 = poolReader,
                    dexRegistry                = dexRegistry,
                    hedged                     = hedged,
                    pairInventory              = pairInventory,
                    cexInventory               = cexInventory,
                    priceFeed                  = priceFeed,
                    dexFeed                    = dexFeed,
                    metrics                    = metrics,
                    telegram                   = telegram,
                    objectMapper               = objectMapper,
                    maxReverts                 = maxReverts,
                    cooldownMin                = cooldownMin,
                    cexFeeProvider             = cexFeeProvider,
                    cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                    gasPriceGwei               = gasPriceGwei,
                    loggingConfig              = loggingConfig,
                    cexRegistry                = cexRegistry,
                    fundingRateService         = fundingRateService,
                    dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                    maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                    gasPriceOracle             = gasPriceOracle,
                    sessionPnlAggregator       = pnlAggregator,
                    toggleService              = toggleService,
                )
            }

            // Thread dedicada por par: garante que o nome do thread nos logs
            // sempre corresponde ao par que está sendo processado.
            val pairScheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "arb-${pair.id}").also { it.isDaemon = true }
            }
            schedulers.add(pairScheduler)

            val future = pairScheduler.scheduleWithFixedDelay(
                { runEngine(engine) },
                pair.tickIntervalMs,  // delay inicial = 1 tick (aguarda startup)
                pair.tickIntervalMs,
                TimeUnit.MILLISECONDS,
            )
            scheduledFutures.add(future)
            log.info("[MULTI-PAR] Engine {} agendado (tick: {} ms)", pair.id, pair.tickIntervalMs)
            engine
        }
    }

    // ── Hot-Reload (NewPairDiscoveredEvent) ───────────────────────────────────

    /**
     * Listener do evento [NewPairDiscoveredEvent] — publicado pelo [OnboardNewPairUseCase]
     * quando um novo par é auto-descoberto com `enabled=true`.
     *
     * Inicia o engine do novo par em runtime sem interromper os pares já ativos.
     * Thread-safe: sincronizado para evitar inicializações simultâneas do mesmo par.
     */
    @EventListener
    @Synchronized
    fun onNewPairDiscovered(event: NewPairDiscoveredEvent) {
        val pair = event.pair
        log.info("[HOT-RELOAD] Novo par descoberto: {} (source={}) — iniciando rastreamento.", pair.id, event.source)
        startTrackingForPair(pair)
    }

    /**
     * Inicia o rastreamento de um novo par em runtime (hot-reload).
     *
     * Fluxo:
     *  1. Registra o par no DEX feed (adiciona poolId ao WebSocket existente).
     *  2. Conecta novos WebSockets CEX se necessário (Binance order book).
     *  3. Registra candidatos PERP no funding rate service.
     *  4. Cria o engine adequado (ArbEngine / AltArbEngine / PerpArbEngine).
     *  5. Agenda o engine num scheduler dedicado.
     *
     * Guarda: pré-flight deve ter completado ([preflightDone] = true) para
     * que o engine comece a avaliar imediatamente após o agendamento.
     */
    @Synchronized
    fun startTrackingForPair(pair: PairConfig) {
        val sharedUsdc    = sharedUsdcRef    ?: run { log.error("[HOT-RELOAD] sharedUsdcRef não inicializado — abortando hot-reload para {}", pair.id); return }
        val pnlAggregator = pnlAggregatorRef ?: run { log.error("[HOT-RELOAD] pnlAggregatorRef não inicializado — abortando hot-reload para {}", pair.id); return }
        val cexRegistry   = cexRegistryRef   ?: run { log.error("[HOT-RELOAD] cexRegistryRef não inicializado — abortando hot-reload para {}", pair.id); return }

        // 1. Registra o par no DEX feed (reconecta WebSocket incluindo o novo poolId)
        try {
            dexFeed.registerPairs(listOf(pair))
        } catch (e: Exception) {
            log.error("[HOT-RELOAD][{}] Falha ao registrar no DEX feed: {}", pair.id, e.message)
            return
        }

        // 2. Conecta novos streams CEX Binance se necessário
        val binanceCandidates = pair.cexCandidates.filter { it.exchangeId.uppercase() == "BINANCE" }
        if (binanceCandidates.isNotEmpty() && binanceClientRef != null) {
            val newSymbols = binanceCandidates.map { it.productId }.distinct()
                .filter { sym -> trackedBinanceSymbols.none { it.equals(sym, ignoreCase = true) } }

            if (newSymbols.isNotEmpty()) {
                trackedBinanceSymbols.addAll(newSymbols)
                if (binanceBookFeedRef != null) {
                    binanceBookFeedRef!!.addSymbolsAndReconnect(newSymbols)
                } else {
                    binanceBookFeedRef = BinanceOrderBookFeed(trackedBinanceSymbols.toList()).also { it.connect() }
                }
                log.info("[HOT-RELOAD] Binance WebSocket atualizado com novos símbolos: {}", newSymbols)

                // Registra PERP symbols como Futures
                binanceCandidates
                    .filter { it.tradeType == CexTradeType.PERP }
                    .map { it.productId }
                    .distinct()
                    .forEach { sym ->
                        binanceClientRef!!.registerFuturesSymbol(sym)
                        log.info("[HOT-RELOAD] Binance símbolo {} registrado como Futures", sym)
                    }
            }
        }

        // 3. Registra candidatos PERP no funding rate service
        pair.cexCandidates.forEach { candidate ->
            fundingRateService.registerPerpCandidate(candidate.exchangeId, candidate.productId, candidate.tradeType)
        }

        // 4. Valida que há ao menos uma exchange ativa para o par
        val activeCandidates = pair.cexCandidates.filter { cexRegistry.isEnabled(it.exchangeId) }
        if (activeCandidates.isEmpty()) {
            log.error("[HOT-RELOAD][{}] Nenhuma exchange ativa. Exchanges: {}. Engine NÃO iniciado.",
                pair.id, pair.cexCandidates.map { it.exchangeId })
            return
        }

        // 5. Cria o engine adequado ao tipo do par
        val pairInventory = PairInventoryService(
            pair       = pair,
            wallet     = wallet,
            priceFeed  = priceFeed,
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )

        val isPerpOnly = pair.cexCandidates.isNotEmpty() &&
            pair.cexCandidates.all { it.tradeType == CexTradeType.PERP }

        val engine = when {
            isPerpOnly -> {
                log.info("[HOT-RELOAD] Par {} PERP-only — instanciando PerpArbEngine", pair.id)
                PerpArbEngine(
                    pair                       = pair,
                    execution                  = execution,
                    poolReader                 = poolReader,
                    dexRegistry                = dexRegistry,
                    hedged                     = hedged,
                    pairInventory              = pairInventory,
                    cexInventory               = cexInventory,
                    priceFeed                  = priceFeed,
                    dexFeed                    = dexFeed,
                    metrics                    = metrics,
                    telegram                   = telegram,
                    objectMapper               = objectMapper,
                    maxReverts                 = maxReverts,
                    cooldownMin                = cooldownMin,
                    cexFeeProvider             = cexFeeProvider,
                    cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                    gasPriceGwei               = gasPriceGwei,
                    loggingConfig              = loggingConfig,
                    cexRegistry                = cexRegistry,
                    fundingRateService         = fundingRateService,
                    dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                    maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                    gasPriceOracle             = gasPriceOracle,
                    sessionPnlAggregator       = pnlAggregator,
                    toggleService              = toggleService,
                    perpMarginService          = perpMarginService,
                )
            }
            pair.baseIsNativeEth -> ArbEngine(
                pair                       = pair,
                execution                  = execution,
                poolReader                 = poolReader,
                dexRegistry                = dexRegistry,
                hedged                     = hedged,
                pairInventory              = pairInventory,
                cexInventory               = cexInventory,
                priceFeed                  = priceFeed,
                dexFeed                    = dexFeed,
                metrics                    = metrics,
                telegram                   = telegram,
                objectMapper               = objectMapper,
                maxReverts                 = maxReverts,
                cooldownMin                = cooldownMin,
                cexFeeProvider             = cexFeeProvider,
                cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                gasPriceGwei               = gasPriceGwei,
                loggingConfig              = loggingConfig,
                cexRegistry                = cexRegistry,
                fundingRateService         = fundingRateService,
                dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                gasPriceOracle             = gasPriceOracle,
                sessionPnlAggregator       = pnlAggregator,
                toggleService              = toggleService,
            )
            else -> AltArbEngine(
                pair                       = pair,
                execution                  = execution,
                poolReader                 = poolReader,
                dexRegistry                = dexRegistry,
                hedged                     = hedged,
                pairInventory              = pairInventory,
                cexInventory               = cexInventory,
                priceFeed                  = priceFeed,
                dexFeed                    = dexFeed,
                metrics                    = metrics,
                telegram                   = telegram,
                objectMapper               = objectMapper,
                maxReverts                 = maxReverts,
                cooldownMin                = cooldownMin,
                cexFeeProvider             = cexFeeProvider,
                cooldownBetweenTradesMs    = cooldownBetweenTradesMs,
                gasPriceGwei               = gasPriceGwei,
                loggingConfig              = loggingConfig,
                cexRegistry                = cexRegistry,
                fundingRateService         = fundingRateService,
                dailyLossLimitUsd          = exitProps.dailyLossLimitUsd,
                maxConcurrentPerpPositions = exitProps.maxConcurrentPerpPositions,
                gasPriceOracle             = gasPriceOracle,
                sessionPnlAggregator       = pnlAggregator,
                toggleService              = toggleService,
            )
        }

        // 6. Agenda o engine num scheduler dedicado (uma thread por par)
        val pairScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "arb-${pair.id}").also { it.isDaemon = true }
        }
        schedulers.add(pairScheduler)

        val future = pairScheduler.scheduleWithFixedDelay(
            { runEngine(engine) },
            pair.tickIntervalMs,
            pair.tickIntervalMs,
            TimeUnit.MILLISECONDS,
        )
        scheduledFutures.add(future)
        log.info("[HOT-RELOAD] Engine {} agendado com sucesso (tick: {} ms)", pair.id, pair.tickIntervalMs)
    }

    @PreDestroy
    fun shutdown() {
        log.warn("[MULTI-PAR] Shutdown iniciado — sinalizando engines para parar novas execuções.")
        hedged.beginShutdown()

        val openPositions = try { hedged.openPerpCount() } catch (_: Exception) { -1 }
        if (openPositions > 0) {
            log.warn("[MULTI-PAR] {} posição(ões) PERP ainda aberta(s) no momento do shutdown. " +
                "Posições serão reconciliadas no próximo startup.", openPositions)
        }

        scheduledFutures.forEach { it.cancel(false) }
        schedulers.forEach { scheduler ->
            scheduler.shutdown()
            try {
                if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow()
                }
            } catch (_: InterruptedException) {
                scheduler.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
        log.info("[MULTI-PAR] Engines alternativos encerrados.")
    }

    // ─── Private helpers ──────────────────────────────────────────────────────

    /**
     * Wrapper de execução do engine: captura exceções não tratadas para
     * evitar que o scheduler cancele o agendamento por erro inesperado.
     *
     * O gate [preflightDone] impede execução antes de todos os pre-flight checks
     * completarem. Os primeiros ticks que chegam antes de [ApplicationReadyEvent]
     * são descartados silenciosamente.
     */
    private fun runEngine(engine: BaseArbEngine) {
        if (!preflightDone.get()) return
        try {
            engine.evaluate()
        } catch (e: Exception) {
            log.error("[MULTI-PAR][{}] Exceção não tratada no evaluate(): {}",
                engine.pair.id, e.message, e)
        }
    }

    /**
     * Valida que cada par ativo tem uma pool V4 real on-chain com sqrtPriceX96 > 0,
     * e que o fee tier configurado no YAML corresponde ao fee tier real da pool.
     *
     * Comportamento:
     *  - Fee tier correto → log INFO com preço atual
     *  - Pool encontrada com fee tier diferente → lança [IllegalStateException] com a correção
     *  - Pool não encontrada em nenhum tier → lança [IllegalStateException]
     *
     * Falha no startup (fail-fast) é preferível a silêncio: uma pool com fee tier errado
     * nunca recebe eventos do [UniswapDexPriceFeed] e nunca retorna preço via [fetchDexPrice].
     */
    private fun validateActivePairPools(activePairs: List<PairConfig>) {
        if (activePairs.isEmpty()) return
        log.info("[MULTI-PAR] Validando pools para {} par(es) ativo(s)...", activePairs.size)

        val failures = mutableListOf<String>()

        // Guard fail-fast: pares V3 ativos quando blockchain.uniswap-v3.enabled=false
        val activeProtocols = dexRegistry.activeProtocols()
        val v3PairsWithoutAdapter = activePairs.filter { it.dexProtocol == DexProtocol.UNISWAP_V3
            && DexProtocol.UNISWAP_V3 !in activeProtocols }
        if (v3PairsWithoutAdapter.isNotEmpty()) {
            throw IllegalStateException(
                "[MULTI-PAR] ${v3PairsWithoutAdapter.size} par(es) com dex_protocol=UNISWAP_V3 ativo(s), " +
                "mas blockchain.uniswap-v3.enabled=false. " +
                "Pares afetados: ${v3PairsWithoutAdapter.map { it.id }}. " +
                "Defina UNISWAP_V3_ENABLED=true ou desative os pares V3 no banco."
            )
        }

        for (pair in activePairs) {
            // Pares V3: roteia descoberta via DexAdapterRegistry
            if (pair.dexProtocol == DexProtocol.UNISWAP_V3) {
                validateV3Pool(pair, failures)
                continue
            }

            // Pares V4: lógica original via PoolStateReader
            val discovery = try {
                poolReader.discoverActivePool(pair)
            } catch (e: Exception) {
                log.error("[MULTI-PAR][{}] Falha ao consultar StateView: {}", pair.id, e.message)
                failures.add("${pair.id}: RPC error — ${e.message}")
                continue
            }

            when {
                discovery == null -> {
                    log.error(
                        "[MULTI-PAR][{}] POOL NÃO ENCONTRADA — nenhum fee tier conhecido " +
                        "({}) retornou sqrtPriceX96 > 0. Verifique se a pool existe na " +
                        "Uniswap V4 Base e se hooks-address está correto.",
                        pair.id,
                        PoolStateReader.KNOWN_FEE_TIERS
                            .map { (f, t) -> "fee=$f/tick=$t" },
                    )
                    failures.add("${pair.id}: pool ausente em todos os fee tiers")
                }

                // multiFeeEnabled=true: o engine seleciona dinamicamente o melhor fee tier a cada ciclo.
                // O fee tier no YAML serve apenas como fallback — divergência é um aviso, não erro fatal.
                pair.multiFeeEnabled && (discovery.feeTier != pair.poolFee || discovery.tickSpacing != pair.poolTickSpacing) -> {
                    log.info(
                        "[MULTI-PAR][{}] Pool V4 OK (multi-fee SOR) — fee mais líquido on-chain: {}  " +
                        "tickSpacing={}  preço={} USDC. (YAML pool-fee={} é fallback.)",
                        pair.id,
                        discovery.feeTier,
                        discovery.tickSpacing,
                        discovery.price.setScale(4, RoundingMode.HALF_UP),
                        pair.poolFee,
                    )
                }

                discovery.feeTier != pair.poolFee || discovery.tickSpacing != pair.poolTickSpacing -> {
                    log.error(
                        "[MULTI-PAR][{}] FEE TIER DIVERGENTE — " +
                        "YAML: pool-fee={} pool-tick-spacing={} | " +
                        "On-chain: pool-fee={} pool-tick-spacing={} | " +
                        "Preço atual: {} USDC. " +
                        "Corrija o application.yml antes de iniciar.",
                        pair.id,
                        pair.poolFee, pair.poolTickSpacing,
                        discovery.feeTier, discovery.tickSpacing,
                        discovery.price.setScale(4, RoundingMode.HALF_UP),
                    )
                    failures.add(
                        "${pair.id}: pool-fee=${pair.poolFee} no YAML, " +
                        "real on-chain é fee=${discovery.feeTier} tickSpacing=${discovery.tickSpacing}"
                    )
                }

                else -> log.info(
                    "[MULTI-PAR][{}] Pool V4 OK — fee={} ({}%)  tickSpacing={}  preço={} USDC",
                    pair.id,
                    discovery.feeTier,
                    BigDecimal(discovery.feeTier)
                        .divide(BigDecimal("10000"), 2, RoundingMode.HALF_UP),
                    discovery.tickSpacing,
                    discovery.price.setScale(4, RoundingMode.HALF_UP),
                )
            }
        }

        if (failures.isNotEmpty()) {
            throw IllegalStateException(
                "[MULTI-PAR] ${failures.size} par(es) com configuração de pool inválida — " +
                "corrija o application.yml antes de iniciar:\n" +
                failures.joinToString("\n") { "  • $it" }
            )
        }
    }

    /**
     * Garante aprovação MAX_UINT256 dos tokens base de todos os pares configurados.
     * Executado no startup, antes do primeiro tick de qualquer engine.
     *
     * Pares V4: base tokens aprovados no Router V2 (ArbitrageRouterV2).
     * Pares V3: base tokens + USDC aprovados no SwapRouter02, cujo endereço vem de [v3Props].
     *   - Base token: necessário para DEX_SELL (SwapRouter02 precisa de transferFrom)
     *   - USDC: necessário para DEX_BUY (SwapRouter02 precisa de transferFrom de USDC)
     */
    private fun ensureApprovalsForConfiguredPairs(sharedUsdc: SharedUsdcReserve) {
        val allPairs = pairProps.allConfiguredPairs()
        if (allPairs.isEmpty()) return

        // Popula o cache inicial de USDC no SharedUsdcReserve
        try {
            sharedUsdc.fetchFreshBalance(wallet)
            log.info("[MULTI-PAR] USDC compartilhado inicializado: {} USDC",
                sharedUsdc.currentBalance().setScale(2, RoundingMode.HALF_UP))
        } catch (e: Exception) {
            log.warn("[MULTI-PAR] Falha ao inicializar saldo USDC compartilhado: {}", e.message)
        }

        val enabledNonNative = allPairs.filter { it.enabled && !it.baseIsNativeEth }

        // ── V4: base tokens → Router V2 (ArbitrageRouterV2) ─────────────────────
        val v4Tokens = enabledNonNative
            .filter { it.dexProtocol == DexProtocol.UNISWAP_V4 }
            .map { it.baseToken.symbol to it.baseToken.address }
            .distinctBy { it.second }

        if (v4Tokens.isNotEmpty()) {
            log.info("[MULTI-PAR] Aprovações V4 → RouterV2: {}", v4Tokens.map { it.first })
            wallet.ensureStartupApprovalsForTokens(v4Tokens)
        }

        // ── V3: base tokens + USDC → SwapRouter02 ───────────────────────────────
        val v3Pairs = enabledNonNative.filter { it.dexProtocol == DexProtocol.UNISWAP_V3 }
        if (v3Pairs.isEmpty()) return

        val usdcAddress = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
        val v3Router    = v3Props.routerAddress

        val v3BaseTokens = v3Pairs
            .map { it.baseToken.symbol to it.baseToken.address }
            .distinctBy { it.second }
        val v3Tokens = (v3BaseTokens + listOf("USDC" to usdcAddress)).distinctBy { it.second }

        log.info("[MULTI-PAR] Aprovações V3 → SwapRouter02 ({}): {}", v3Router, v3Tokens.map { it.first })
        wallet.ensureStartupApprovalsForTokens(v3Tokens, spenderAddress = v3Router)
    }

    /**
     * Valida que a pool V3 do par existe on-chain para o fee tier exato configurado.
     * Adiciona falha em [failures] se a pool não for encontrada.
     *
     * Usa [DexSwapPort.fetchPrice] que internamente chama factory.getPool(tokenA, tokenB, poolFee)
     * e depois slot0() — valida exatamente o fee tier configurado, sem iterar outros tiers.
     * Isso evita false-positives quando existem múltiplas pools V3 (ex: fee=100 e fee=500)
     * para o mesmo par — [discoverPool] retornaria o primeiro encontrado (fee=100), causando
     * falha de startup por divergência mesmo que a pool fee=500 exista.
     */
    private fun validateV3Pool(pair: PairConfig, failures: MutableList<String>) {
        log.info("[MULTI-PAR][{}] Validando pool V3 (fee={})...", pair.id, pair.poolFee)
        val price = try {
            dexRegistry.forPair(pair).fetchPrice(pair)
        } catch (e: Exception) {
            log.error("[MULTI-PAR][{}] Falha ao consultar factory V3: {}", pair.id, e.message)
            failures.add("${pair.id}: V3 factory RPC error — ${e.message}")
            return
        }
        if (price == null) {
            log.error(
                "[MULTI-PAR][{}] POOL V3 NÃO ENCONTRADA — fee={} não tem pool ativa na UniswapV3Factory. " +
                "Verifique se o fee tier e o endereço dos tokens estão corretos.",
                pair.id, pair.poolFee,
            )
            failures.add("${pair.id}: pool V3 ausente para fee=${pair.poolFee}")
        } else {
            log.info(
                "[MULTI-PAR][{}] Pool V3 OK — fee={}  preço={} USDC",
                pair.id, pair.poolFee,
                price.setScale(4, RoundingMode.HALF_UP),
            )
        }
    }
}
