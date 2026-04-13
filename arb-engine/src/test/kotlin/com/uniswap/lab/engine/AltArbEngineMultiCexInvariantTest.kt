package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.*
import com.uniswap.lab.core.blockchain.WalletManager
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
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Testes invariantes do Smart Order Routing multi-CEX.
 *
 * Verifica que:
 *  1. Engine roteia para Binance quando seu bid é maior que OKX (DEX_SELL).
 *  2. Engine roteia para OKX quando seu ask é menor que Binance (DEX_BUY).
 *  3. Zero fee leakage — cexOverride é passado ao HedgedExecutionService.
 *  4. Quando apenas OKX está em cexCandidates, engine usa OKX sem consultar Binance.
 */
class AltArbEngineMultiCexInvariantTest {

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
    private val okxClient         = mockk<CexTradeClient>(relaxed = true)
    private val binanceClient     = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider    = mockk<CexFeeProvider>(relaxed = true)
    private val wallet            = mockk<WalletManager>(relaxed = true)
    private val fundingRate       = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle         = mockk<com.uniswap.lab.core.blockchain.GasPriceOracle>(relaxed = true)

    /** Par UNI/USDC com OKX + Binance como CEX candidatas. */
    private val uniPair = PairConfig(
        id                    = "UNI/USDC",
        baseToken             = TokenDescriptor("UNI", "0x1f9840a85d5aF5bf1D1762F925BDADdC4201F984", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 3000,
        poolTickSpacing       = 60,
        cexTradingProductId   = "UNI-USDT",
        cexPriceFeedProductId = "UNI-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("1.0"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("50.00"),
        cexBaseDecimals       = 2,
        enabled               = true,
        cexCandidates         = listOf(
            CexExchangeConfig("OKX",     "UNI-USDT"),
            CexExchangeConfig("BINANCE", "UNIUSDT"),
        ),
    )

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    private lateinit var sharedUsdc: SharedUsdcReserve
    private lateinit var pairInventory: PairInventoryService
    private lateinit var engine: AltArbEngine

    @BeforeEach
    fun setup() {
        sharedUsdc    = SharedUsdcReserve()
        pairInventory = PairInventoryService(
            pair       = uniPair,
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        engine = AltArbEngine(
            pair                    = uniPair,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = pairInventory,
            cexInventory            = cexInventory,
            priceFeed               = priceFeed,
            dexFeed                 = dexFeed,
            metrics                 = metrics,
            telegram                = telegram,
            objectMapper            = objectMapper,
            cexFeeProvider          = cexFeeProvider,
            cexRegistry             = cexRegistry,
            cooldownBetweenTradesMs = 0L,
            gasPriceGwei            = 0.1,
            loggingConfig           = ArbitrageLoggingConfig(skipLogsEnabled = false),
            fundingRateService      = fundingRate,
            gasPriceOracle          = gasOracle,
        )
        every { okxClient.exchangeId() } returns "OKX"
        every { binanceClient.exchangeId() } returns "BINANCE"
        every { cexRegistry.getClient("OKX") } returns okxClient
        every { cexRegistry.getClient("BINANCE") } returns binanceClient
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("8.80")
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("8.80")
        // Saldo ETH para verificação de reserva de gas
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        // Saldo do token base no wallet DEX — necessário para resolveBaseForSell() e computeSellTradeSize()
        every { wallet.getErc20BalanceRaw(any(), any()) } returns
            BigDecimal("200").multiply(BigDecimal("1e18")).toBigInteger()
        // Preço ETH para cálculo de gas (AltArbEngine.resolveEthPriceForGas)
        every { priceFeed.getLatestPriceFor(any()) } returns BigDecimal("3000.0")
        // Por padrão, sem WebSocket book → fallback REST via client.getOrderBookDepth
        every { cexRegistry.getBook(any(), any()) } returns null
        // Base balance para verificação CEX DEX_BUY
        every { cexInventory.getBaseBalance(any()) } returns BigDecimal("100.0")
        every { cexInventory.refreshBaseBalance(any()) } returns BigDecimal("100.0")
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("0.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("0.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        sharedUsdc.update(BigDecimal("500"))
    }

    // ── Invariante 1 ─────────────────────────────────────────────────────────

    /**
     * Invariante 1 — engine roteia para Binance quando bid é maior (DEX_SELL).
     *
     * OKX book:     bid=8.40, ask=8.45  (book raso/inferior)
     * Binance book: bid=8.55, ask=8.60  (book mais profundo e melhor bid)
     * DEX price: 8.80 (> cexAsk → DEX_SELL)
     *
     * Router deve selecionar Binance → cexOverride passado ao HedgedExecutionService.
     */
    @Test
    fun `engine roteia para Binance quando bid e maior para DEX_SELL`() {
        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.40"), BigDecimal("10"))),   // raso
            asks = listOf(BookLevel(BigDecimal("8.45"), BigDecimal("10"))),
        )
        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.55"), BigDecimal("100"))),  // maior bid
            asks = listOf(BookLevel(BigDecimal("8.60"), BigDecimal("100"))),
        )

        every { okxClient.getOrderBookDepth(any(), any()) } returns okxBook
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook

        val cexOverrideSlot = slot<CexTradeClient?>()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), captureNullable(cexOverrideSlot), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "b1", netProfitUsd = BigDecimal("0.50"))

        engine.evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(cexOverrideSlot.captured)
            .`as`("cexOverride deve ser binanceClient quando Binance tem melhor bid")
            .isSameAs(binanceClient)
    }

    // ── Invariante 2 ─────────────────────────────────────────────────────────

    /**
     * Invariante 2 — engine usa OKX quando seu ask é menor (DEX_BUY).
     *
     * OKX book:     bid=8.60, ask=8.65  (ask mais barato)
     * Binance book: bid=8.70, ask=8.80  (ask mais caro)
     * DEX price: 8.20 (< cexBid → DEX_BUY)
     *
     * Router deve selecionar OKX → cexOverride = okxClient.
     */
    @Test
    fun `engine usa OKX quando ask e menor para DEX_BUY`() {
        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.60"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.65"), BigDecimal("100"))),  // menor ask
        )
        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.70"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.80"), BigDecimal("100"))),  // ask mais caro
        )

        every { okxClient.getOrderBookDepth(any(), any()) } returns okxBook
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook
        // DEX price abaixo do cexBid → DEX_BUY
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("8.20")
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("8.20")

        val cexOverrideSlot = slot<CexTradeClient?>()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), captureNullable(cexOverrideSlot), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "o1", netProfitUsd = BigDecimal("0.40"))

        engine.evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), eq(TradeDirection.DEX_BUY), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(cexOverrideSlot.captured)
            .`as`("cexOverride deve ser okxClient quando OKX tem melhor ask")
            .isSameAs(okxClient)
    }

    // ── Invariante 3 ─────────────────────────────────────────────────────────

    /**
     * Invariante 3 — zero fee leakage: cexOverride é sempre propagado ao HedgedExecutionService.
     *
     * Garante que o engine nunca executa a CEX errada. O HedgedExecutionService usa
     * cexOverride para chamar activeCex.placeMarketOrder — se o override não for propagado,
     * a ordem iria para OKX mesmo quando Binance foi selecionada pelo router.
     *
     * Cenário DEX_SELL: DEX price (9.20) > cexMidPrice (8.825) → direção DEX_SELL.
     * Para DEX_SELL, router seleciona exchange com maior bid → Binance (bid=9.00 > OKX bid=8.80).
     */
    @Test
    fun `cexOverride e sempre propagado ao HedgedExecutionService`() {
        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("9.00"), BigDecimal("500"))),
            asks = listOf(BookLevel(BigDecimal("9.05"), BigDecimal("500"))),
        )
        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.80"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("8.85"), BigDecimal("10"))),
        )

        every { okxClient.getOrderBookDepth(any(), any()) } returns okxBook
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook
        // DEX price acima do cexMidPrice (8.825) → DEX_SELL; Binance vence com maior bid (9.00)
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("9.20")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("9.20")

        val cexOverrideSlot = slot<CexTradeClient?>()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), captureNullable(cexOverrideSlot), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "b2", netProfitUsd = BigDecimal("1.00"))

        engine.evaluate()

        assertThat(cexOverrideSlot.captured)
            .`as`("cexOverride deve ser propagado ao HedgedExecutionService — zero fee leakage")
            .isNotNull
            .isSameAs(binanceClient)
    }

    // ── Invariante 4 ─────────────────────────────────────────────────────────

    /**
     * Invariante 4 — sem Binance em cexCandidates, engine usa apenas OKX.
     *
     * Quando cexCandidates contém apenas OKX, binanceClient nunca é consultado.
     */
    @Test
    fun `sem Binance em cexCandidates engine usa OKX como unica CEX`() {
        val pairOkxOnly = uniPair.copy(
            cexCandidates = listOf(CexExchangeConfig("OKX", "UNI-USDT")),
        )
        val engineSemBinance = AltArbEngine(
            pair                    = pairOkxOnly,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = PairInventoryService(
                pair       = pairOkxOnly,
                wallet     = wallet,
                priceFeed  = mockk(relaxed = true),
                defaults   = defaults,
                sharedUsdc = sharedUsdc,
            ),
            cexInventory            = cexInventory,
            priceFeed               = priceFeed,
            dexFeed                 = dexFeed,
            metrics                 = metrics,
            telegram                = telegram,
            objectMapper            = objectMapper,
            cexFeeProvider          = cexFeeProvider,
            cexRegistry             = cexRegistry,
            cooldownBetweenTradesMs = 0L,
            gasPriceGwei            = 0.1,
            loggingConfig           = ArbitrageLoggingConfig(skipLogsEnabled = false),
            fundingRateService      = fundingRate,
            gasPriceOracle          = gasOracle,
        )

        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.50"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.55"), BigDecimal("100"))),
        )
        every { okxClient.getOrderBookDepth(any(), any()) } returns okxBook

        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "o1", netProfitUsd = BigDecimal("0.30"))

        engineSemBinance.evaluate()

        // Binance nunca deve ser consultada
        verify(exactly = 0) { binanceClient.getOrderBookDepth(any(), any()) }
        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
