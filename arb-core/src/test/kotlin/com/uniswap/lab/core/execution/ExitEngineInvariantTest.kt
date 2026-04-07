package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.exit.ExitEngineService
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.ApplicationEventPublisher
import java.math.BigDecimal
import java.time.Instant

/**
 * Testes invariantes do Exit Engine.
 *
 * Cobre as 19 invariantes de segurança:
 *  1. closeHedgePosition rejeita status != CLOSING
 *  2. DEX de saída inverte direção
 *  3. CEX de saída inverte lado
 *  4. PERP propaga tradeType=PERP
 *  5. SPOT propaga tradeType=SPOT
 *  6. DEX falha → revertToOpen=true, CEX não chamada
 *  7. P&L abaixo do mínimo → sem fechamento
 *  8. P&L suficiente → CAS + fechamento
 *  9. CAS false → sem fechamento (idempotência)
 * 10. Posição expirada → fechamento independente de P&L
 * 11. tradeType propagado intacto
 * 12. PERP fecha de emergência quando funding loss excede limite
 * 13. SPOT não é afetado pelo guard de funding PERP
 * 14. inverse() é involução
 * 15. staleClosingTimeoutMs default ≥ 300s
 * 16. DEFAULT_SELF_ARB_THRESHOLD = 0.5%
 * 17. SHADOW_OPEN é fechado via caminho shadow (sem CAS, sem DEX call)
 * 18. SHADOW_OPEN PERP não infla o contador openPerpPositions
 * 19. PnL shadow é calculado a partir dos preços de entrada e saída
 *
 * Nota: HedgeRepository usa fake manual em vez de MockK para evitar problemas
 * com @JvmInline value class HedgeEntryId nos matchers.
 */
class ExitEngineInvariantTest {

    // ─── Fake HedgeRepository (evita MockK value class issues) ───────────────

    private inner class FakeHedgeRepository : HedgeRepository {
        val savedEntries = mutableListOf<HedgeEntry>()
        var openEntries: List<HedgeEntry> = emptyList()
        var casResult: Boolean = false
        var casCallCount: Int = 0
        var closedEntries = mutableListOf<HedgeEntryId>()
        var lastClosedNetPnl: BigDecimal? = null

        override fun save(entry: HedgeEntry): HedgeEntry = entry.also { savedEntries.add(it) }
        override fun findPending(): List<HedgeEntry> = emptyList()
        override fun findByClientOrderId(clientOrderId: String): HedgeEntry? = null
        override fun markResolved(
            id: HedgeEntryId,
            cexOrderId: String,
            filledSize: BigDecimal,
            avgFillPrice: BigDecimal,
        ): HedgeEntry? = null
        override fun deleteById(id: HedgeEntryId) {}
        override fun findAllOpen(): List<HedgeEntry> = openEntries
        override fun findStaleClosing(before: Instant): List<HedgeEntry> = emptyList()
        override fun compareAndSetClosing(id: HedgeEntryId): Boolean {
            casCallCount++
            return casResult
        }
        override fun markClosed(
            id:             HedgeEntryId,
            exitDexPrice:   BigDecimal,
            exitCexPrice:   BigDecimal,
            exitGasCostUsd: BigDecimal?,
            netPnlUsd:      BigDecimal?,
        ): HedgeEntry? {
            closedEntries.add(id)
            lastClosedNetPnl = netPnlUsd
            return null
        }
        override fun addFundingFee(id: HedgeEntryId, fee: BigDecimal): BigDecimal? = null
        override fun findAllOrphan(): List<HedgeEntry> = emptyList()

        fun reset() {
            savedEntries.clear()
            openEntries = emptyList()
            casResult = false
            casCallCount = 0
            closedEntries.clear()
            lastClosedNetPnl = null
        }
    }

    // ─── Mocks e fixtures ─────────────────────────────────────────────────────

    private val dex          = mockk<ExecutionService>()
    private val cex          = mockk<CexTradeClient>(relaxed = true)
    private val priceFeed    = mockk<PriceFeed>(relaxed = true)
    private val publisher    = mockk<ApplicationEventPublisher>(relaxed = true)
    private val poolReader   = mockk<PoolStateReader>(relaxed = true)
    private val cexRegistry         = mockk<CexClientRegistry>(relaxed = true)
    private val cexRegistryProvider = mockk<ObjectProvider<CexClientRegistry>>()
    private val cexFeeProvider       = mockk<com.uniswap.lab.cex.CexFeeProvider>(relaxed = true)
    private val pairProvider = mockk<PairConfigProvider>(relaxed = true)
    private val telegram     = mockk<TelegramNotifier>(relaxed = true)
    private val gasPriceOracle = mockk<GasPriceOracle>(relaxed = true)

    private val fakeRepo = FakeHedgeRepository()

    private lateinit var hedgedService: HedgedExecutionService
    private lateinit var exitEngine:    ExitEngineService

    private val mockPair = PairConfig(
        id                    = "ETH/USDC",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDC",
        cexPriceFeedProductId = "ETH-USDC",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        cexBaseDecimals       = 6,
        enabled               = true,
    )

    private val mockCexResult = CexOrderResult(
        orderId      = "exit-cex-order-1",
        filled       = true,
        filledSize   = BigDecimal("1.0"),
        filledValue  = BigDecimal("3000.0"),
        avgFillPrice = BigDecimal("3000.0"),
        fee          = BigDecimal("0.30"),
    )

    private fun openEntry(
        direction: TradeDirection = TradeDirection.DEX_BUY,
        tradeType: CexTradeType  = CexTradeType.SPOT,
        status:    HedgeStatus   = HedgeStatus.OPEN,
        createdAt: Instant       = Instant.now(),
    ) = HedgeEntry(
        id            = HedgeEntryId.generate(),
        pair          = "ETH/USDC",
        clientOrderId = "testorder",
        cexOrderId    = "cex-entry",
        direction     = direction,
        sizeBase      = BigDecimal("1.0"),
        filled        = true,
        filledSize    = BigDecimal("1.0"),
        avgFillPrice  = BigDecimal("2900.0"),
        createdAt     = createdAt,
        resolvedAt    = null,
        exchangeId    = "OKX",
        tradeType     = tradeType,
        status        = status,
    )

    @BeforeEach
    fun setup() {
        fakeRepo.reset()
        every { cexRegistryProvider.getObject() } returns cexRegistry
        hedgedService = HedgedExecutionService(
            dex                 = dex,
            cex                 = cex,
            hedgeRepo           = fakeRepo,
            priceFeed           = priceFeed,
            publisher           = publisher,
            gasPriceOracle      = gasPriceOracle,
            cexRegistryProvider = cexRegistryProvider,
            dexRegistry         = mockk(relaxed = true),
            cexFeeProvider      = cexFeeProvider,
        )
        val props = ExitEngineProperties(
            enabled               = true,
            checkIntervalMs       = 5_000L,
            minExitProfitUsd      = BigDecimal("0.50"),
            softMaxPositionAgeMs  = 14_400_000L,
            hardMaxPositionAgeMs  = 28_800_000L,
            staleClosingTimeoutMs = 60_000L,
        )
        every { gasPriceOracle.fetchEip1559Params() } returns GasPriceOracle.Eip1559Params(
            maxPriorityFeePerGas = java.math.BigInteger.valueOf(100_000_000L),
            maxFeePerGas         = java.math.BigInteger.valueOf(200_000_000L),
            baseFee              = java.math.BigInteger.valueOf(100_000_000L),
        )
        exitEngine = ExitEngineService(
            hedgeRepo          = fakeRepo,
            pairConfigProvider = pairProvider,
            poolReader         = poolReader,
            dexRegistry        = mockk(relaxed = true),
            cexRegistry        = cexRegistry,
            cexFeeProvider     = cexFeeProvider,
            hedgedExecution    = hedgedService,
            props              = props,
            telegram           = telegram,
            gasPriceOracle     = gasPriceOracle,
            priceFeed          = priceFeed,
        )
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { cex.exchangeId() } returns "OKX"
        every { pairProvider.activePairs() } returns listOf(mockPair)
    }

    // ─── Invariante 1: closeHedgePosition rejeita status != CLOSING ──────────

    @Test
    fun `Invariante 1 - closeHedgePosition rejeita entry com status diferente de CLOSING`() {
        val entry = openEntry(status = HedgeStatus.OPEN)
        assertThatThrownBy {
            hedgedService.closeHedgePosition(
                entry                = entry,
                exitDexPrice         = BigDecimal("3100.0"),
                exitCexExpectedPrice = BigDecimal("3100.0"),
                exitCexClient        = cex,
                pair                 = mockPair,
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("status=CLOSING")
        verify(exactly = 0) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 2: DEX de saída inverte direção ───────────────────────────

    @Test
    fun `Invariante 2 - saída DEX_BUY usa DEX_SELL (inverte direção)`() {
        val entry = openEntry(direction = TradeDirection.DEX_BUY, status = HedgeStatus.CLOSING)
        val dexSlot = slot<TradeDirection>()
        every { dex.executePairTrade(any(), capture(dexSlot), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xabc")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockCexResult

        hedgedService.closeHedgePosition(
            entry                = entry,
            exitDexPrice         = BigDecimal("3100.0"),
            exitCexExpectedPrice = BigDecimal("3100.0"),
            exitCexClient        = cex,
            pair                 = mockPair,
        )

        assertThat(dexSlot.captured).isEqualTo(TradeDirection.DEX_SELL)
    }

    // ─── Invariante 3: CEX de saída inverte lado ─────────────────────────────

    @Test
    fun `Invariante 3 - saída DEX_SELL usa CEX SELL (inverte lado)`() {
        val entry = openEntry(direction = TradeDirection.DEX_SELL, status = HedgeStatus.CLOSING)
        val cexSideSlot = slot<String>()
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xdef")
        every { cex.placeMarketOrder(any(), capture(cexSideSlot), any(), any(), any(), any(), any(), any()) } returns mockCexResult

        hedgedService.closeHedgePosition(
            entry                = entry,
            exitDexPrice         = BigDecimal("3100.0"),
            exitCexExpectedPrice = BigDecimal("3100.0"),
            exitCexClient        = cex,
            pair                 = mockPair,
        )

        // DEX_SELL entry → exit is DEX_BUY → cexSide = DEX_BUY.cexSide = "SELL"
        assertThat(cexSideSlot.captured).isEqualTo("SELL")
    }

    // ─── Invariante 4: PERP propaga tradeType=PERP ───────────────────────────

    @Test
    fun `Invariante 4 - closeHedgePosition propaga tradeType PERP para CEX`() {
        val entry = openEntry(direction = TradeDirection.DEX_BUY, tradeType = CexTradeType.PERP,
            status = HedgeStatus.CLOSING)
        val tradeTypeSlot = slot<CexTradeType>()
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0x123")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), capture(tradeTypeSlot), any(), any()) } returns mockCexResult

        hedgedService.closeHedgePosition(
            entry                = entry,
            exitDexPrice         = BigDecimal("3100.0"),
            exitCexExpectedPrice = BigDecimal("3100.0"),
            exitCexClient        = cex,
            pair                 = mockPair,
        )

        assertThat(tradeTypeSlot.captured).isEqualTo(CexTradeType.PERP)
    }

    // ─── Invariante 5: SPOT propaga tradeType=SPOT ───────────────────────────

    @Test
    fun `Invariante 5 - closeHedgePosition propaga tradeType SPOT para CEX`() {
        val entry = openEntry(direction = TradeDirection.DEX_BUY, tradeType = CexTradeType.SPOT,
            status = HedgeStatus.CLOSING)
        val tradeTypeSlot = slot<CexTradeType>()
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0x456")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), capture(tradeTypeSlot), any(), any()) } returns mockCexResult

        hedgedService.closeHedgePosition(
            entry                = entry,
            exitDexPrice         = BigDecimal("3100.0"),
            exitCexExpectedPrice = BigDecimal("3100.0"),
            exitCexClient        = cex,
            pair                 = mockPair,
        )

        assertThat(tradeTypeSlot.captured).isEqualTo(CexTradeType.SPOT)
    }

    // ─── Invariante 6: DEX falha → revertToOpen=true, CEX não chamada ────────

    @Test
    fun `Invariante 6 - DEX de saída falha retorna revertToOpen e nao chama CEX`() {
        val entry = openEntry(status = HedgeStatus.CLOSING)
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = false, revertReason = "DEX revert test")

        val result = hedgedService.closeHedgePosition(
            entry                = entry,
            exitDexPrice         = BigDecimal("3100.0"),
            exitCexExpectedPrice = BigDecimal("3100.0"),
            exitCexClient        = cex,
            pair                 = mockPair,
        )

        assertThat(result.success).isFalse()
        assertThat(result.revertToOpen).isTrue()
        verify(exactly = 0) { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 7: P&L abaixo do mínimo → sem fechamento ─────────────────

    @Test
    fun `Invariante 7 - PnL abaixo do minimo nao aciona fechamento`() {
        val entry = openEntry()  // DEX_BUY → saída DEX_SELL
        fakeRepo.openEntries = listOf(entry)
        // DEX_SELL: exitDexPrice < exitCexPrice → spread negativo
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2900.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2898.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("2902.0"), BigDecimal("1.0"))),
        )

        exitEngine.evaluate()

        assertThat(fakeRepo.casCallCount).isEqualTo(0)
        verify(exactly = 0) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 8: P&L suficiente → CAS + fechamento ─────────────────────

    @Test
    fun `Invariante 8 - PnL suficiente aciona CAS e fechamento`() {
        val entry = openEntry(direction = TradeDirection.DEX_BUY) // saída: DEX_SELL
        fakeRepo.openEntries = listOf(entry)
        fakeRepo.casResult = true
        // DEX_SELL: exitDexPrice=3200 > exitCexPrice(bestBid)=3100 → spread positivo
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("3200.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3100.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("3105.0"), BigDecimal("1.0"))),
        )
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xexit")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockCexResult

        exitEngine.evaluate()

        assertThat(fakeRepo.casCallCount).isEqualTo(1)
        verify(exactly = 1) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 9: CAS false → sem fechamento (idempotência) ─────────────

    @Test
    fun `Invariante 9 - CAS false nao executa fechamento (idempotencia)`() {
        val entry = openEntry(direction = TradeDirection.DEX_BUY)
        fakeRepo.openEntries = listOf(entry)
        fakeRepo.casResult = false  // outro worker já reservou
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("3200.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3100.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("3105.0"), BigDecimal("1.0"))),
        )

        exitEngine.evaluate()

        assertThat(fakeRepo.casCallCount).isEqualTo(1)
        verify(exactly = 0) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 10: Posição expirada → fechamento independente de P&L ────

    @Test
    fun `Invariante 10 - posicao expirada (hard timeout) fecha independente do PnL`() {
        val ancientEntry = openEntry(
            direction = TradeDirection.DEX_BUY,
            createdAt = Instant.now().minusMillis(30_000_000L), // > 28.8M (8 horas atrás)
        )
        fakeRepo.openEntries = listOf(ancientEntry)
        fakeRepo.casResult = true
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2900.0") // spread ruim
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns null
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xexpiry")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockCexResult

        exitEngine.evaluate()

        assertThat(fakeRepo.casCallCount).isEqualTo(1)
        verify(exactly = 1) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 10.1: Soft Timeout fecha em Break-Even ───────────────────

    @Test
    fun `Invariante 10_1 - soft timeout fecha se PnL for zero ou positivo`() {
        val softAncientEntry = openEntry(
            direction = TradeDirection.DEX_BUY,
            createdAt = Instant.now().minusMillis(15_000_000L), // > 14.4M, < 28.8M
        )
        fakeRepo.openEntries = listOf(softAncientEntry)
        fakeRepo.casResult = true
        // Cenário Break-Even com CEX fee descontada:
        // DEX exit = 2910, CEX bid = 2900.
        // Spread = (2910 - 2900) * 1 = $10 bruto.
        // Pool fee (0.05% de 2910) = $1.455. Gas ≈ $0 (gas oracle mockado = 0).
        // CEX exit fee (0.05% de 2900) = $1.45.
        // estimatedPnl = 10 - 1.455 - 0 - 1.45 ≈ +$7.09 → positivo e >= break-even.
        // Como o minExitProfitUsd é $0.50, fecha via soft timeout (>= breakeven).
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2910.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2900.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("2905.0"), BigDecimal("1.0"))),
        )
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xbreakeven")

        exitEngine.evaluate()

        assertThat(fakeRepo.casCallCount).isEqualTo(1)
        verify(exactly = 1) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 11: tradeType propagado intacto no HedgeEntry ────────────

    @Test
    fun `Invariante 11 - tradeType PERP persistido no HedgeEntry ao criar posicao`() {
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xnew")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockCexResult
        every { cex.getBestBidAsk(any()) } returns Pair(BigDecimal("3000.0"), BigDecimal("3005.0"))
        every { priceFeed.getLatestPriceFor(any()) } returns BigDecimal("3000.0")

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_BUY,
            amount            = BigDecimal("1.0"),
            dexPrice          = BigDecimal("2990.0"),
            cexAsk            = BigDecimal("3010.0"),
            cexBid            = BigDecimal("3000.0"),
            expectedFillPrice = BigDecimal("3005.0"),
            tradeType         = CexTradeType.PERP,
        )

        val firstSaved = fakeRepo.savedEntries.firstOrNull()
        assertThat(firstSaved).isNotNull
        assertThat(firstSaved!!.tradeType).isEqualTo(CexTradeType.PERP)
        assertThat(firstSaved.status).isEqualTo(HedgeStatus.OPEN)
    }

    // ─── Invariante 12: PERP com funding loss excessivo fecha de emergência ──

    @Test
    fun `Invariante 12 - PERP fecha de emergencia quando funding loss excede limite`() {
        val entry = openEntry(
            direction = TradeDirection.DEX_BUY,
            tradeType = CexTradeType.PERP,
        ).copy(accumulatedFundingFees = BigDecimal("20.00")) // Notional = 2900, 0.5% = 14.50. Então 20 > Limite dinâmico
        fakeRepo.openEntries = listOf(entry)
        fakeRepo.casResult = true
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2900.0") // spread ruim
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns null
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xemergency")
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockCexResult

        exitEngine.evaluate()

        // Deve ter tentado fechar via CAS, independente de spread/P&L
        assertThat(fakeRepo.casCallCount).isEqualTo(1)
        verify(exactly = 1) { dex.executePairTrade(any(), any(), any(), any(), any()) }
    }

    // ─── Invariante 13: SPOT não é afetado pelo guard de funding PERP ───────

    @Test
    fun `Invariante 13 - SPOT nao e afetado pelo guard de funding PERP`() {
        val entry = openEntry(
            direction = TradeDirection.DEX_BUY,
            tradeType = CexTradeType.SPOT,
        ).copy(accumulatedFundingFees = BigDecimal("100.00")) // > threshold mas é SPOT
        fakeRepo.openEntries = listOf(entry)
        // DEX_SELL: exitDexPrice=2900 < exitCexPrice(bestBid)=2898 → spread negativo → sem close
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2900.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2898.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("2902.0"), BigDecimal("1.0"))),
        )

        exitEngine.evaluate()

        // SPOT ignora funding guard → avalia P&L normal → spread negativo → sem close
        assertThat(fakeRepo.casCallCount).isEqualTo(0)
    }

    // ─── Invariante 14: inverse() é involução ────────────────────────────────

    @Test
    fun `Invariante 14 - inverse() e involucao DEX_BUY e DEX_SELL`() {
        assertThat(TradeDirection.DEX_BUY.inverse()).isEqualTo(TradeDirection.DEX_SELL)
        assertThat(TradeDirection.DEX_SELL.inverse()).isEqualTo(TradeDirection.DEX_BUY)
        assertThat(TradeDirection.DEX_BUY.inverse().inverse()).isEqualTo(TradeDirection.DEX_BUY)
        assertThat(TradeDirection.DEX_SELL.inverse().inverse()).isEqualTo(TradeDirection.DEX_SELL)
    }

    // ─── Invariante 15: staleClosingTimeoutMs é >= 300s ──────────────────────

    @Test
    fun `Invariante 15 - staleClosingTimeoutMs default e 300 segundos`() {
        val defaultProps = ExitEngineProperties()
        assertThat(defaultProps.staleClosingTimeoutMs).isGreaterThanOrEqualTo(300_000L)
    }

    // ─── Invariante 16: self-arb threshold padrão é 0.5% ─────────────────────

    @Test
    fun `Invariante 16 - DEFAULT_SELF_ARB_THRESHOLD e 0_5 pct`() {
        assertThat(HedgedExecutionService.DEFAULT_SELF_ARB_THRESHOLD)
            .isEqualByComparingTo(BigDecimal("0.005"))
    }

    // ─── Invariante 17: SHADOW_OPEN fecha via caminho shadow sem CAS nem DEX ──

    @Test
    fun `Invariante 17 - SHADOW_OPEN e fechado sem CAS e sem execucao DEX`() {
        val shadowEntry = openEntry(
            direction = TradeDirection.DEX_BUY,
            tradeType = CexTradeType.PERP,
            status    = HedgeStatus.SHADOW_OPEN,
        ).copy(
            entryDexPrice = BigDecimal("2900.0"),
            avgFillPrice  = BigDecimal("2905.0"),
        )
        fakeRepo.openEntries = listOf(shadowEntry)
        // DEX_BUY exit → DEX_SELL. Spread viável: exitDex(3100) > bestAsk(3095).
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("3100.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3090.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("3095.0"), BigDecimal("1.0"))),
        )

        exitEngine.evaluate()

        // CAS nunca deve ser chamado para shadow entries
        assertThat(fakeRepo.casCallCount).isEqualTo(0)
        // DEX real nunca deve ser chamado para shadow entries
        verify(exactly = 0) { dex.executePairTrade(any(), any(), any(), any(), any()) }
        // markClosed deve ter sido chamado
        assertThat(fakeRepo.closedEntries).hasSize(1)
        assertThat(fakeRepo.closedEntries[0]).isEqualTo(shadowEntry.id)
    }

    // ─── Invariante 18: SHADOW_OPEN PERP não infla o contador openPerpPositions ──

    @Test
    fun `Invariante 18 - SHADOW_OPEN PERP nao infla o contador de PERPs reais`() {
        val realPerpEntry = openEntry(tradeType = CexTradeType.PERP, status = HedgeStatus.OPEN)
        val shadowPerpEntry = openEntry(tradeType = CexTradeType.PERP, status = HedgeStatus.SHADOW_OPEN)
        fakeRepo.openEntries = listOf(realPerpEntry, shadowPerpEntry)

        // Re-inicializa o serviço para que o @PostConstruct initPerpCounter rode
        hedgedService = HedgedExecutionService(
            dex                 = dex,
            cex                 = cex,
            hedgeRepo           = fakeRepo,
            priceFeed           = priceFeed,
            publisher           = publisher,
            gasPriceOracle      = gasPriceOracle,
            cexRegistryProvider = cexRegistryProvider,
            dexRegistry         = mockk(relaxed = true),
            cexFeeProvider      = cexFeeProvider,
        )
        hedgedService.initPerpCounter()

        // Apenas a posição OPEN real deve contar — a shadow deve ser ignorada
        assertThat(hedgedService.openPerpCount()).isEqualTo(1)
    }

    // ─── Invariante 19: PnL shadow calculado a partir dos preços de entrada/saída ──

    @Test
    fun `Invariante 19 - PnL shadow e calculado usando precos de entrada e saida reais`() {
        // Entrada DEX_BUY: comprou 1 ETH a $2900 DEX / $2905 CEX
        // Saída: DEX_SELL a $3100 (exit DEX), CEX BUY a bestAsk $3095 (fecha short CEX)
        // dexPnl = (3100 - 2900) * 1 = +$200
        // cexPnl = (2905 - 3095) * 1 = -$190  (short CEX fecha comprando mais caro)
        // netPnl = 200 - 190 - 0 (sem funding, sem entryGasCostUsd) = +$10.0000
        val shadowEntry = openEntry(
            direction = TradeDirection.DEX_BUY,
            tradeType = CexTradeType.PERP,
            status    = HedgeStatus.SHADOW_OPEN,
        ).copy(
            entryDexPrice = BigDecimal("2900.0"),
            avgFillPrice  = BigDecimal("2905.0"),
        )
        fakeRepo.openEntries = listOf(shadowEntry)
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("3100.0")
        every { cexRegistry.getClient("OKX") } returns cex
        every { cexRegistry.getBook("OKX", any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3090.0"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("3095.0"), BigDecimal("1.0"))),
        )

        exitEngine.evaluate()

        assertThat(fakeRepo.lastClosedNetPnl).isNotNull
        assertThat(fakeRepo.lastClosedNetPnl!!).isGreaterThan(BigDecimal.ZERO)
        // dexPnl(200) + cexPnl(-190) = 10.00, menos exitCexFeeEst(0.0005 * 3095 * 1.0 = 1.5475) = 8.4525
        assertThat(fakeRepo.lastClosedNetPnl!!).isGreaterThan(BigDecimal("8.0"))
        assertThat(fakeRepo.lastClosedNetPnl!!).isLessThan(BigDecimal("10.0"))
    }
}
