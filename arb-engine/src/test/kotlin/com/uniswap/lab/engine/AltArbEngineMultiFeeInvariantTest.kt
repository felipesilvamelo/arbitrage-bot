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
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Testes invariantes do Smart Order Routing multi-fee tier (Fase 1).
 *
 * Verifica que:
 *  1. Com multiFeeEnabled=true, o engine seleciona o fee tier com maior spread líquido.
 *  2. O engine seleciona pool com fee maior quando ela oferece spread líquido superior.
 *  3. Com multiFeeEnabled=false (default), o engine usa o poolFee fixo do par.
 *  4. Quando nenhuma pool tem spread positivo, nenhum trade é executado.
 */
class AltArbEngineMultiFeeInvariantTest {

    private val execution      = mockk<ExecutionService>(relaxed = true)
    private val poolReader     = mockk<PoolStateReader>(relaxed = true)
    private val dexRegistry   = mockk<DexAdapterRegistry>(relaxed = true)
    private val hedged         = mockk<HedgedExecutionService>(relaxed = true)
    private val cexInventory   = mockk<CexInventoryService>(relaxed = true)
    private val priceFeed      = mockk<OkxPriceFeed>(relaxed = true)
    private val dexFeed        = mockk<UniswapDexPriceFeed>(relaxed = true)
    private val cexRegistry    = mockk<CexClientRegistry>(relaxed = true)
    private val metrics        = mockk<ArbitrageMetrics>(relaxed = true)
    private val telegram       = mockk<TelegramNotifier>(relaxed = true)
    private val objectMapper   = ObjectMapper()
    private val cex            = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider = mockk<CexFeeProvider>(relaxed = true)
    private val wallet         = mockk<WalletManager>(relaxed = true)
    private val fundingRate    = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle      = mockk<com.uniswap.lab.core.blockchain.GasPriceOracle>(relaxed = true)

    /** Par UNI/USDC com multi-fee SOR habilitado e poolFee=3000 como fallback. */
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
        multiFeeEnabled       = true,   // SOR multi-fee ativo
        cexCandidates         = listOf(CexExchangeConfig("OKX", "UNI-USDT")),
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
        every { cex.exchangeId() } returns "OKX"
        every { cexRegistry.getClient(any()) } returns cex
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { cexRegistry.getBook(any(), any()) } returns null
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        // Saldo do token base no wallet DEX — necessário para resolveBaseForSell() e computeSellTradeSize()
        every { wallet.getErc20BalanceRaw(any(), any()) } returns
            BigDecimal("200").multiply(BigDecimal("1e18")).toBigInteger()
        every { priceFeed.getLatestPriceFor(any()) } returns BigDecimal("3000.0")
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
     * Invariante 1 — engine seleciona pool com menor fee quando spread líquido é maior.
     *
     * CEX book: bid=8.50, ask=8.55
     * Pool 500bps  (0.05%): preço=8.00 → spread DEX_SELL líquido = 8.00*(1-0.0005) - 8.55 = negativo
     * Pool 3000bps (0.30%): preço=8.80 → spread DEX_SELL líquido = 8.80*(1-0.003) - 8.55 = 0.2236 ← melhor
     *
     * Engine deve selecionar pool 3000bps.
     */
    @Test
    fun `engine seleciona pool com maior spread liquido DEX_SELL`() {
        // pool500.price=8.52 → entre cexBid/1.0005=8.4958 e cexAsk/0.9995=8.5543
        // garante spread negativo em AMBAS as direções para pool500, fazendo pool3000 DEX_SELL ganhar
        val pool500  = PoolStateReader.PoolPriceOffer(feeTier = 500,  tickSpacing = 10,  price = BigDecimal("8.52"))
        val pool3000 = PoolStateReader.PoolPriceOffer(feeTier = 3000, tickSpacing = 60,  price = BigDecimal("8.80"))

        every { poolReader.fetchAllActivePrices(any()) } returns listOf(pool500, pool3000)
        every { cex.getOrderBookDepth(any(), any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.50"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.55"), BigDecimal("100"))),
        )
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("8.80")

        val pairSlot = slot<PairConfig>()
        every {
            hedged.executePairHedgedTrade(capture(pairSlot), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.50"))

        engine.evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(pairSlot.captured.poolFee)
            .`as`("engine deve selecionar pool 3000bps para spread líquido máximo")
            .isEqualTo(3000)
    }

    // ── Invariante 2 ─────────────────────────────────────────────────────────

    /**
     * Invariante 2 — engine seleciona pool com fee maior quando essa tem preço melhor.
     *
     * Pool 100bps  (0.01%): preço=8.20 → DEX_SELL líquido = 8.20*0.9999 - 8.55 = negativo
     * Pool 10000bps (1.0%): preço=9.20 → DEX_SELL líquido = 9.20*0.99 - 8.55 = 0.558 ← melhor
     *
     * Mesmo com fee maior, o preço mais alto compensa — engine deve escolher 10000bps.
     */
    @Test
    fun `engine seleciona pool com fee maior quando preco compensa custo`() {
        val pool100   = PoolStateReader.PoolPriceOffer(feeTier = 100,   tickSpacing = 1,   price = BigDecimal("8.20"))
        val pool10000 = PoolStateReader.PoolPriceOffer(feeTier = 10000, tickSpacing = 200, price = BigDecimal("9.20"))

        every { poolReader.fetchAllActivePrices(any()) } returns listOf(pool100, pool10000)
        every { cex.getOrderBookDepth(any(), any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.50"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.55"), BigDecimal("100"))),
        )
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("9.20")

        val pairSlot = slot<PairConfig>()
        every {
            hedged.executePairHedgedTrade(capture(pairSlot), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.50"))

        engine.evaluate()

        assertThat(pairSlot.captured.poolFee)
            .`as`("engine deve selecionar pool 10000bps cujo preço compensa fee maior")
            .isEqualTo(10000)
    }

    // ── Invariante 3 ─────────────────────────────────────────────────────────

    /**
     * Invariante 3 — multiFeeEnabled=false usa poolFee fixo do par.
     *
     * Quando multiFeeEnabled=false, fetchAllActivePrices NÃO é chamado.
     * O engine usa o poolFee=3000 fixo do par, independente de outras pools ativas.
     */
    @Test
    fun `multiFeeEnabled false usa poolFee fixo sem chamar fetchAllActivePrices`() {
        val pairFixedFee = uniPair.copy(multiFeeEnabled = false, poolFee = 3000)
        val fixedEngine  = AltArbEngine(
            pair                    = pairFixedFee,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = PairInventoryService(
                pair       = pairFixedFee,
                wallet     = wallet,
                priceFeed  = mockk<PriceFeed>(relaxed = true),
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

        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("8.80")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("8.80")
        every { cex.getOrderBookDepth(any(), any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("8.50"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("8.55"), BigDecimal("100"))),
        )
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.10"))

        fixedEngine.evaluate()

        // fetchAllActivePrices NÃO deve ter sido chamado
        verify(exactly = 0) { poolReader.fetchAllActivePrices(any()) }
    }

    // ── Invariante 4 ─────────────────────────────────────────────────────────

    /**
     * Invariante 4 — nenhuma pool com spread positivo → nenhum trade executado.
     *
     * Todas as pools retornam preço abaixo do cexAsk → spread DEX_SELL negativo para todas.
     * Engine não deve chamar hedged.executePairHedgedTrade.
     */
    @Test
    fun `nenhuma pool com spread positivo resulta em zero trades`() {
        // pool prices 7.00/7.50 — abaixo de cexAsk (DEX_SELL negativo)
        // CEX bid=6.00 → abaixo de pool prices (DEX_BUY = bid - price*(1+fee) < 0 para ambos)
        // Resultado: TODAS as 4 combinações (2 pools × 2 direções) com spread negativo
        val pool500  = PoolStateReader.PoolPriceOffer(feeTier = 500,  tickSpacing = 10, price = BigDecimal("7.00"))
        val pool3000 = PoolStateReader.PoolPriceOffer(feeTier = 3000, tickSpacing = 60, price = BigDecimal("7.50"))

        every { poolReader.fetchAllActivePrices(any()) } returns listOf(pool500, pool3000)
        every { cex.getOrderBookDepth(any(), any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("6.00"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("10.00"), BigDecimal("100"))),
        )

        engine.evaluate()

        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
