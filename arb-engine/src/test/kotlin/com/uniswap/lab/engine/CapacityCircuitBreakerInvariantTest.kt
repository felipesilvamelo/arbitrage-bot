package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexSnapshot
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.cex.PerpMarginService
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.core.service.TradingStateManager
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import java.math.BigDecimal

/**
 * Testes de integração do circuit breaker de capacidade no [PerpArbEngine].
 *
 * Verifica que quando [TradingStateManager.isEntryPaused] retorna true,
 * o [BaseArbEngine.evaluate] aborta na primeira linha ANTES de qualquer
 * chamada a RPC, CEX API ou cálculo de spread — garantindo economia de
 * cotas de infraestrutura.
 *
 * Cenários cobertos:
 *  1. Paused → evaluate() não toca em nenhum serviço externo (zero I/O)
 *  2. Resumed → evaluate() processa normalmente (chama CEX book, DEX feed, etc.)
 *  3. Ciclo completo: running → paused → resumed
 *  4. Engine sem TradingStateManager (null) → sempre executa (retrocompatibilidade)
 */
class CapacityCircuitBreakerInvariantTest {

    private val execution         = mockk<ExecutionService>(relaxed = true)
    private val poolReader        = mockk<PoolStateReader>(relaxed = true)
    private val dexRegistry       = mockk<DexAdapterRegistry>(relaxed = true)
    private val hedged            = mockk<HedgedExecutionService>(relaxed = true)
    private val cexInventory      = mockk<CexInventoryService>(relaxed = true)
    private val priceFeed         = mockk<OkxPriceFeed>(relaxed = true)
    private val dexFeed           = mockk<UniswapDexPriceFeed>(relaxed = true)
    private val cexRegistry       = mockk<CexClientRegistry>(relaxed = true)
    private val metrics           = mockk<ArbitrageMetrics>(relaxed = true)
    private val telegram          = mockk<TelegramNotifier>(relaxed = true)
    private val objectMapper      = ObjectMapper()
    private val cex               = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider    = mockk<CexFeeProvider>(relaxed = true)
    private val fundingRate       = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle         = mockk<GasPriceOracle>(relaxed = true)
    private val perpMarginService = mockk<PerpMarginService>(relaxed = true)
    private val publisher         = mockk<ApplicationEventPublisher>(relaxed = true)

    private val exitProps = ExitEngineProperties(maxConcurrentPerpPositions = 3)

    private val pair = PairConfig(
        id                    = "ETH/USDT-PERP",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDT", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDT-SWAP",
        cexPriceFeedProductId = "ETH-USDT-SWAP",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("100"),
        cexBaseDecimals       = 6,
        enabled               = true,
        cexCandidates         = listOf(
            CexExchangeConfig("OKX", "ETH-USDT-SWAP", tradeType = CexTradeType.PERP),
        ),
    )

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    private val validBook = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("3000"), BigDecimal("1.0"))),
        asks = listOf(BookLevel(BigDecimal("3001"), BigDecimal("1.0"))),
    )

    private lateinit var sharedUsdc: SharedUsdcReserve
    private lateinit var tradingStateManager: TradingStateManager

    @BeforeEach
    fun setup() {
        sharedUsdc = SharedUsdcReserve()
        sharedUsdc.update(BigDecimal("5000"))
        tradingStateManager = TradingStateManager(hedged, exitProps, publisher)

        every { cex.exchangeId() } returns "OKX"
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook(any(), any()) } returns null
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { fundingRate.getLatestFundingRate(any(), any()) } returns BigDecimal.ZERO
        every { hedged.openPerpCount() } returns 0
        every { hedged.openShadowPerpCount() } returns 0
        every { hedged.isShuttingDown() } returns false
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        every { gasOracle.fetchEip1559Params() } returns mockk(relaxed = true)
        every { cex.getOrderBookDepth(any(), any()) } returns validBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
    }

    private fun buildEngine(stateManager: TradingStateManager? = tradingStateManager): PerpArbEngine {
        val pairInventory = PairInventoryService(
            pair       = pair,
            wallet     = mockk {
                every { getEthBalanceRaw(any()) } returns
                    BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
            },
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return PerpArbEngine(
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
            cexFeeProvider             = cexFeeProvider,
            cexRegistry                = cexRegistry,
            cooldownBetweenTradesMs    = 0L,
            gasPriceGwei               = 0.1,
            loggingConfig              = ArbitrageLoggingConfig(skipLogsEnabled = false),
            fundingRateService         = fundingRate,
            maxConcurrentPerpPositions = 3,
            gasPriceOracle             = gasOracle,
            perpMarginService          = perpMarginService,
            tradingStateManager        = stateManager,
        )
    }

    // ── Invariante 1: PAUSED → zero I/O ──────────────────────────────────────

    /**
     * Quando o TradingStateManager indica que o sistema está saturado,
     * evaluate() deve abortar ANTES de qualquer interação com serviços externos.
     *
     * Verifica que NENHUM dos seguintes é chamado:
     *  - hedged.isShuttingDown() (nem sequer checa shutdown)
     *  - cexRegistry.getClient() (zero chamadas CEX)
     *  - dexFeed.latestPriceFor() (zero chamadas DEX WebSocket)
     *  - poolReader.fetchDexPrice() (zero chamadas RPC)
     *  - hedged.executePairHedgedTrade() (nenhum trade executado)
     */
    @Test
    fun `should skip ALL processing when entry scanners are paused`() {
        // Arrange: saturar o TradingStateManager
        every { hedged.openPerpCount() } returns 3
        tradingStateManager.checkCapacity()
        assertThat(tradingStateManager.isEntryPaused()).isTrue()

        val engine = buildEngine()

        // Act
        engine.evaluate()

        // Assert: ZERO interações com serviços externos
        verify(exactly = 0) { hedged.isShuttingDown() }
        verify(exactly = 0) { cex.getOrderBookDepth(any(), any()) }
        verify(exactly = 0) { dexFeed.latestPriceFor(any()) }
        verify(exactly = 0) { poolReader.fetchDexPrice(any()) }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    // ── Invariante 2: RUNNING → processamento normal ─────────────────────────

    /**
     * Quando o TradingStateManager indica que há slots disponíveis,
     * evaluate() deve prosseguir normalmente e consultar o CEX book.
     */
    @Test
    fun `should process normally when entry scanners are NOT paused`() {
        // Arrange: abaixo do limite
        every { hedged.openPerpCount() } returns 1
        tradingStateManager.checkCapacity()
        assertThat(tradingStateManager.isEntryPaused()).isFalse()

        val engine = buildEngine()

        // Act
        engine.evaluate()

        // Assert: pelo menos tentou obter o order book (processamento normal)
        verify(atLeast = 1) { hedged.isShuttingDown() }
    }

    // ── Invariante 3: Ciclo completo RUNNING → PAUSED → RUNNING ─────────────

    /**
     * Simula o ciclo completo:
     *  1. Engine roda normalmente (slots disponíveis)
     *  2. Posições saturadas → engine para de processar
     *  3. ExitEngine fecha uma posição → engine volta a processar
     */
    @Test
    fun `should follow full lifecycle pause and resume`() {
        val engine = buildEngine()

        // Fase 1: RUNNING — engine processa
        every { hedged.openPerpCount() } returns 1
        tradingStateManager.checkCapacity()
        engine.evaluate()
        verify(atLeast = 1) { hedged.isShuttingDown() }

        // Fase 2: PAUSED — engine para (sem novas chamadas a isShuttingDown)
        every { hedged.openPerpCount() } returns 3
        tradingStateManager.checkCapacity()
        assertThat(tradingStateManager.isEntryPaused()).isTrue()

        // Limpar contadores de invocação para isolar a próxima chamada
        io.mockk.clearMocks(hedged, answers = false, recordedCalls = true, childMocks = false)
        every { hedged.openPerpCount() } returns 3
        every { hedged.openShadowPerpCount() } returns 0
        every { hedged.isShuttingDown() } returns false

        engine.evaluate()
        // Não deve ter chamado isShuttingDown (abortou antes)
        verify(exactly = 0) { hedged.isShuttingDown() }

        // Fase 3: RESUMED — ExitEngine fechou uma posição
        every { hedged.openPerpCount() } returns 2
        tradingStateManager.checkCapacity()
        assertThat(tradingStateManager.isEntryPaused()).isFalse()

        engine.evaluate()
        // Agora deve processar novamente
        verify(atLeast = 1) { hedged.isShuttingDown() }
    }

    // ── Invariante 4: Retrocompatibilidade (tradingStateManager = null) ──────

    /**
     * Quando tradingStateManager não é injetado (null), o engine deve
     * processar normalmente — garantindo retrocompatibilidade com engines
     * que não participam do circuit breaker.
     */
    @Test
    fun `should process normally when tradingStateManager is null`() {
        // Arrange: engine sem TradingStateManager
        val engine = buildEngine(stateManager = null)

        // Act
        engine.evaluate()

        // Assert: processamento normal (chamou isShuttingDown)
        verify(atLeast = 1) { hedged.isShuttingDown() }
    }

    // ── Invariante 5: Múltiplos evaluate() consecutivos enquanto pausado ─────

    /**
     * Verifica que chamadas repetidas a evaluate() enquanto pausado
     * continuam sendo O(1) sem side effects ou acúmulo de estado.
     */
    @Test
    fun `should remain O1 across multiple evaluate calls while paused`() {
        // Arrange: saturar
        every { hedged.openPerpCount() } returns 3
        tradingStateManager.checkCapacity()

        val engine = buildEngine()

        // Act: 100 chamadas consecutivas enquanto pausado
        repeat(100) { engine.evaluate() }

        // Assert: ZERO interações com qualquer serviço
        verify(exactly = 0) { hedged.isShuttingDown() }
        verify(exactly = 0) { cex.getOrderBookDepth(any(), any()) }
        verify(exactly = 0) { dexFeed.latestPriceFor(any()) }
    }
}
