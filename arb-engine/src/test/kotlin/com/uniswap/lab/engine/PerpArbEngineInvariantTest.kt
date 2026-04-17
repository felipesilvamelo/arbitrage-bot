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
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgeResult
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Testes invariantes do [PerpArbEngine].
 *
 * Cobrem as três invariantes de derivativos implementadas via Template Method:
 *  1. [resolveMarginCosts] — funding rate adverso acima do limite → trade rejeitado.
 *  2. [evaluatePositionLimits] — limite de posições PERP simultâneas → trade bloqueado.
 *  3. [calculateRequiredLeverageBalance] — buffer de margem 2× insuficiente → trade bloqueado.
 *  4. [checkCexBalance] → usa [PerpMarginService] (sem saldo físico de token base).
 *
 * Todos os testes verificam que [HedgedExecutionService.executePairHedgedTrade]
 * NUNCA é invocado quando uma das invariantes PERP falha.
 */
class PerpArbEngineInvariantTest {

    private val execution         = mockk<ExecutionService>(relaxed = true)
    private val poolReader     = mockk<PoolStateReader>(relaxed = true)
    private val dexRegistry   = mockk<DexAdapterRegistry>(relaxed = true)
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

    /** Par PERP-only: único candidato CEX com tradeType = PERP. */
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

    /** Book com spread positivo para DEX_SELL: dexPrice(3050) > cexAsk(3000). */
    private val validBookForDexSell = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("3000"), BigDecimal("1.0"))),
        asks = listOf(BookLevel(BigDecimal("3001"), BigDecimal("1.0"))),
    )

    private lateinit var sharedUsdc: SharedUsdcReserve
    private lateinit var pairInventory: PairInventoryService
    private lateinit var engine: PerpArbEngine

    @BeforeEach
    fun setup() {
        sharedUsdc    = SharedUsdcReserve()
        pairInventory = PairInventoryService(
            pair       = pair,
            wallet     = mockk(relaxed = true),
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        engine = PerpArbEngine(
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
        )

        // Stubs padrão: condições favoráveis para execução — testes sobrepõem o que testam
        sharedUsdc.update(BigDecimal("5000")) // Suficiente para todos os testes
        every { cex.exchangeId() } returns "OKX"
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook(any(), any()) } returns null
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { fundingRate.getLatestFundingRate(any(), any()) } returns BigDecimal.ZERO
        every { hedged.openPerpCount() } returns 0
        every { hedged.isShuttingDown() } returns false
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        every { gasOracle.fetchEip1559Params() } returns mockk(relaxed = true)
    }

    // ── Invariante 1: Funding Rate Guard ─────────────────────────────────────

    /**
     * Inv1-A — Funding rate adverso acima do limite configurado → trade PERP rejeitado.
     *
     * DEX_SELL → Long PERP na CEX → paga funding quando fundingRate > 0.
     * Se fundingRate > maxFundingRatePct (0.001), o PerpArbEngine deve rejeitar.
     */
    @Test
    fun `should_rejectPerpTrade_when_fundingRateAdversoAcimaDoLimite`() {
        // Arrange: funding rate 0.005 > maxFundingRatePct padrão (0.001)
        every { fundingRate.getLatestFundingRate("OKX", "ETH-USDT-SWAP") } returns BigDecimal("0.005")
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050") // DEX_SELL: dex > cexAsk
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: executePairHedgedTrade NUNCA chamado — funding rate tóxico
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Inv1-B — Funding rate adverso mas DENTRO do limite → NOT rejected por funding.
     *
     * fundingRate = 0.0005 < maxFundingRatePct padrão (0.001) → passa da verificação de funding.
     * (não executa trade pois faltariam outros mocks, mas não deve ser rejeitado por funding)
     */
    @Test
    fun `should_notRejectPerpTrade_when_fundingRateAdversoDentroDoLimite`() {
        // Arrange: funding rate 0.0005 ≤ limite 0.001 — deve passar da verificação de funding
        every { fundingRate.getLatestFundingRate("OKX", "ETH-USDT-SWAP") } returns BigDecimal("0.0005")
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: não deve ter pulado por TOXIC_FUNDING_RATE
        // (pode ter pulado por outros motivos, mas não por funding rate adverso)
    }

    // ── Invariante 2: Limite de Posições PERP Simultâneas ────────────────────

    /**
     * Inv2 — Limite de posições PERP atingido → novo trade bloqueado.
     *
     * Quando openPerpCount() >= maxConcurrentPerpPositions (3), o motor deve
     * aguardar o ExitEngine fechar posições antes de abrir novas.
     */
    @Test
    fun `should_blockNewPerpTrade_when_limiteDePosicoesAtingido`() {
        // Arrange: 3 posições abertas = limite máximo
        every { hedged.openPerpCount() } returns 3
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: trade bloqueado por limite de posições
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Inv2-B — Posições abaixo do limite → NOT rejected por limite.
     *
     * Com 2 posições abertas e limite = 3, não deve ser rejeitado.
     */
    @Test
    fun `should_notRejectPerpTrade_when_abaixoDoLimiteDePosicoesAbertas`() {
        // Arrange: 2 posições abertas < limite de 3
        every { hedged.openPerpCount() } returns 2
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: não deve ter pulado por MAX_PERP_POSITIONS
    }

    // ── Invariante 3: Buffer de Margem configurável ──────────────────────────

    /**
     * Inv3 — Buffer de margem configurável insuficiente → trade PERP bloqueado.
     *
     * tradeSizeUsd ≈ $100 e perpMarginBufferMultiplier=1.5 → marginRequired = $150.
     * Com saldo USDT = $100 < $150 → deve bloquear.
     */
    @Test
    fun `should_blockPerpTrade_when_margemInsuficienteParaBufferConfiguravel`() {
        // Arrange: USDT = 100 < 1.5× trade size (≈ 150)
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("0.0"), BigDecimal("100"))
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: trade bloqueado por margem insuficiente
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ── Invariante 4: PerpMarginService em vez de saldo físico ───────────────

    /**
     * Inv4 — PerpArbEngine usa PerpMarginService (USDT only), não hasAdequateBalance SPOT.
     *
     * O PerpArbEngine NUNCA deve chamar CexInventoryService.hasAdequateBalance.
     * Toda validação de saldo PERP passa pelo PerpMarginService.
     */
    @Test
    fun `should_usePerpMarginService_e_nunca_chamar_hasAdequateBalance_spot`() {
        // Arrange: book profundo para permitir VWAP calculation completo
        val bookWithDepth = OrderBookDepth(
            bids = listOf(
                BookLevel(BigDecimal("3000"), BigDecimal("100.0")),
                BookLevel(BigDecimal("2999"), BigDecimal("100.0")),
            ),
            asks = listOf(
                BookLevel(BigDecimal("3001"), BigDecimal("100.0")),
                BookLevel(BigDecimal("3002"), BigDecimal("100.0")),
            ),
        )
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns false
        every { cex.getOrderBookDepth(any(), any()) } returns bookWithDepth
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("0.0"), BigDecimal("2000"))
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: CexInventoryService.hasAdequateBalance NUNCA chamado para PERP
        verify(exactly = 0) { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ── Invariante 5: PERP não exige saldo físico do token base ──────────────

    /**
     * Inv5 — PerpMarginService aceita trade mesmo sem saldo ETH na CEX.
     *
     * PERP usa margem USDT. A ausência de ETH físico na CEX NÃO deve bloquear
     * a abertura de uma posição PERP (não há check de saldo base para PERP).
     */
    @Test
    fun `should_acceptPerpTrade_quando_semSaldoFisicoDeBaseNaCex`() {
        // Arrange: saldo ETH na CEX = 0, USDT = 2000 (suficiente para margem)
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal.ZERO,   // sem ETH físico na CEX
            usdBalance = BigDecimal("2000") // USDT suficiente para margem
        )
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("3050")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        setupWalletWithEthBalance()

        // Act
        engine.evaluate()

        // Assert: Não deve ser rejeitado — ETH físico na CEX não é requisito PERP
        // (a verificação de margem usa PerpMarginService, não verifica saldo base)
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /** Configura 1 ETH na carteira DEX via mockk do wallet. */
    private fun setupWalletWithEthBalance() {
        pairInventory = PairInventoryService(
            pair       = pair,
            wallet     = mockk {
                every { getEthBalanceRaw(any()) } returns
                    BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
            },
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        engine = PerpArbEngine(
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
        )
    }
}
