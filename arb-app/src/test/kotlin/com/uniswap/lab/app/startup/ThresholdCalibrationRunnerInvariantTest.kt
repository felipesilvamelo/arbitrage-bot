package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.config.AutoTuneProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.persistence.pair.PairConfigService
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Invariantes do [ThresholdCalibrationRunner].
 *
 * Garante que:
 *  1. Todos parâmetros manuais (overwrite=false) → nenhuma I/O, nenhum update
 *  2. selfArbThreshold calculado = slippage + spread + 0.005 para livro líquido
 *  3. Livro com liquidez insuficiente para VWAP → selfArbThreshold fallback 2%
 *  4. tradeSizeUsd == null → selfArbThreshold fallback 2%
 *  5. Exceção da CEX → fallbacks conservadores, startup não propaga a exceção
 *  6. overwrite=false + cexBalanceBufferPct != null → buffer NÃO é sobrescrito
 *  7. overwrite=true + cexBalanceBufferPct != null → buffer É recalibrado
 *  8. spread < 0.1% → buffer = 1.001
 *  9. spread ≥ 0.7% → buffer = 1.015
 * 10. overwrite=false + priceImpactEstPct != null → poolReader NUNCA chamado
 * 11. overwrite=true + priceImpactEstPct != null → priceImpact É recalculado
 * 12. liquidez nula na pool → priceImpactEstPct = 0.005 (fallback)
 * 13. liquidez real → priceImpactEstPct calculado matematicamente e persistido
 */
class ThresholdCalibrationRunnerInvariantTest {

    private val pairConfigProvider = mockk<PairConfigProvider>()
    private val pairConfigService  = mockk<PairConfigService>(relaxed = true)
    private val cexTradeClient     = mockk<CexTradeClient>()
    private val poolReader         = mockk<PoolStateReader>(relaxed = true)

    private fun buildRunner(overwrite: Boolean = false) = ThresholdCalibrationRunner(
        pairConfigProvider = pairConfigProvider,
        pairConfigService  = pairConfigService,
        cexTradeClient     = cexTradeClient,
        poolReader         = poolReader,
        autoTuneProperties = AutoTuneProperties(overwrite = overwrite),
    )

    private fun makePair(
        id: String = "ETH/USDC",
        tradeSizeUsd: BigDecimal? = BigDecimal("500"),
        selfArbThresholdPct: BigDecimal? = null,
        cexBalanceBufferPct: BigDecimal? = null,
        priceImpactEstPct: BigDecimal? = null,
    ) = PairConfig(
        id                    = id,
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDT",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth         = BigDecimal("0.003"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("50"),
        minCexBaseReserve     = BigDecimal("0.01"),
        tickIntervalMs        = 500,
        enabled               = true,
        tradeSizeUsd          = tradeSizeUsd,
        selfArbThresholdPct   = selfArbThresholdPct,
        cexBalanceBufferPct   = cexBalanceBufferPct,
        priceImpactEstPct     = priceImpactEstPct,
    )

    private val liquidBook = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
        asks = listOf(BookLevel(BigDecimal("2002"), BigDecimal("10"))),
    )

    @BeforeEach
    fun setUp() {
        clearAllMocks()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 1: Todos parâmetros manuais + overwrite=false → zero I/O
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 1 - todos parametros configurados manualmente e overwrite=false nao dispara IO`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.035"),
            cexBalanceBufferPct = BigDecimal("1.010"),
            priceImpactEstPct   = BigDecimal("0.002"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        buildRunner(overwrite = false).run(mockk(relaxed = true))

        verify(exactly = 0) { cexTradeClient.getOrderBookDepth(any(), any()) }
        verify(exactly = 0) { poolReader.fetchPoolLiquidity(any()) }
        verify(exactly = 0) { pairConfigService.updateSelfArbThreshold(any(), any()) }
        verify(exactly = 0) { pairConfigService.updateCexBalanceBuffer(any(), any()) }
        verify(exactly = 0) { pairConfigService.updatePriceImpactEstPct(any(), any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 2: Cálculo correto com livro líquido (selfArbThreshold)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 2 - threshold calculado deve ser igual a slippage + spread + noise`() {
        // Pair com buffer e impact já definidos → só selfArb é calibrado
        val pair = makePair(
            tradeSizeUsd        = BigDecimal("1000"),
            cexBalanceBufferPct = BigDecimal("1.005"),
            priceImpactEstPct   = BigDecimal("0.0005"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns liquidBook

        val capturedThreshold = slot<BigDecimal>()
        every { pairConfigService.updateSelfArbThreshold(pair.id, capture(capturedThreshold)) } just Runs

        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, any()) }

        val threshold = capturedThreshold.captured
        assertThat(threshold).isGreaterThanOrEqualTo(BigDecimal("0.005"))
        assertThat(threshold).isLessThan(BigDecimal("0.02"))

        val naturalSpread = (BigDecimal("2002") - BigDecimal("2000"))
            .divide(BigDecimal("2002"), 8, java.math.RoundingMode.HALF_UP)
        assertThat(threshold).isGreaterThanOrEqualTo(naturalSpread.add(BigDecimal("0.005")))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 3: Livro com liquidez insuficiente → selfArbThreshold fallback 2%
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 3 - livro com liquidez insuficiente para VWAP deve gravar fallback 2pct`() {
        val pair = makePair(
            tradeSizeUsd        = BigDecimal("1000000"),
            cexBalanceBufferPct = BigDecimal("1.005"),
            priceImpactEstPct   = BigDecimal("0.0005"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("2002"), BigDecimal("0.001"))),
        )

        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 4: tradeSizeUsd == null → fallback 2%
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 4 - par sem tradeSizeUsd deve gravar fallback 2pct`() {
        val pair = makePair(
            tradeSizeUsd        = null,
            cexBalanceBufferPct = BigDecimal("1.005"),
            priceImpactEstPct   = BigDecimal("0.0005"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns liquidBook

        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 5: Exceção da CEX → fallbacks conservadores, startup não falha
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 5 - excecao da CEX deve gravar fallbacks sem propagar a excecao`() {
        val pair = makePair(
            cexBalanceBufferPct = null,
            priceImpactEstPct   = null,
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } throws RuntimeException("CEX timeout")
        // pool sem liquidez → fallback de impacto
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { poolReader.fetchDexPrice(any()) } returns null

        // não deve lançar exceção
        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
        verify(exactly = 1) { pairConfigService.updateCexBalanceBuffer(pair.id, BigDecimal("1.010")) }
        verify(exactly = 1) { pairConfigService.updatePriceImpactEstPct(pair.id, BigDecimal("0.005")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 6: overwrite=false + cexBalanceBufferPct != null → não sobrescrito
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 6 - overwrite=false com cexBalanceBufferPct manual nao deve ser sobrescrito`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.020"),  // manual
            priceImpactEstPct   = BigDecimal("0.001"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        buildRunner(overwrite = false).run(mockk(relaxed = true))

        verify(exactly = 0) { pairConfigService.updateCexBalanceBuffer(any(), any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 7: overwrite=true + cexBalanceBufferPct != null → recalibrado
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 7 - overwrite=true com cexBalanceBufferPct manual deve ser recalibrado`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.020"),  // manual, mas será sobrescrito
            priceImpactEstPct   = BigDecimal("0.001"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns liquidBook
        // pool com liquidez para não travar no priceImpact
        every { poolReader.fetchPoolLiquidity(any()) } returns BigInteger("1000000000000000000")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2001")

        val capturedBuffer = slot<BigDecimal>()
        every { pairConfigService.updateCexBalanceBuffer(pair.id, capture(capturedBuffer)) } just Runs

        buildRunner(overwrite = true).run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateCexBalanceBuffer(pair.id, any()) }
        // valor deve ser calibrado (não o manual 1.020)
        assertThat(capturedBuffer.captured).isNotEqualByComparingTo(BigDecimal("1.020"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 8: spread < 0.1% → buffer = 1.001
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 8 - spread menor que 0-1pct deve produzir buffer 1-001`() {
        // bid=2000, ask=2001 → spread = 1/2001 ≈ 0.0499% < 0.1%
        val tightBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("2001"), BigDecimal("10"))),
        )
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            priceImpactEstPct   = BigDecimal("0.001"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns tightBook

        val capturedBuffer = slot<BigDecimal>()
        every { pairConfigService.updateCexBalanceBuffer(pair.id, capture(capturedBuffer)) } just Runs

        buildRunner().run(mockk(relaxed = true))

        assertThat(capturedBuffer.captured).isEqualByComparingTo(BigDecimal("1.001"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 9: spread ≥ 0.7% → buffer = 1.015
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 9 - spread maior ou igual a 0-7pct deve produzir buffer 1-015`() {
        // bid=100, ask=101 → spread = 1/101 ≈ 0.99% ≥ 0.7%
        val wideBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("100"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("101"), BigDecimal("100"))),
        )
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            priceImpactEstPct   = BigDecimal("0.001"),
            tradeSizeUsd        = BigDecimal("50"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns wideBook

        val capturedBuffer = slot<BigDecimal>()
        every { pairConfigService.updateCexBalanceBuffer(pair.id, capture(capturedBuffer)) } just Runs

        buildRunner().run(mockk(relaxed = true))

        assertThat(capturedBuffer.captured).isEqualByComparingTo(BigDecimal("1.015"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 10: overwrite=false + priceImpactEstPct != null → poolReader nunca chamado
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 10 - overwrite=false com priceImpactEstPct manual nunca chama poolReader`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.005"),
            priceImpactEstPct   = BigDecimal("0.003"),  // manual
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        buildRunner(overwrite = false).run(mockk(relaxed = true))

        verify(exactly = 0) { poolReader.fetchPoolLiquidity(any()) }
        verify(exactly = 0) { poolReader.fetchDexPrice(any()) }
        verify(exactly = 0) { pairConfigService.updatePriceImpactEstPct(any(), any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 11: overwrite=true + priceImpactEstPct != null → recalibrado
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 11 - overwrite=true com priceImpactEstPct manual deve ser recalibrado`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.005"),
            priceImpactEstPct   = BigDecimal("0.003"),  // manual, mas será sobrescrito
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns liquidBook
        every { poolReader.fetchPoolLiquidity(any()) } returns BigInteger("1000000000000000000")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2001")

        buildRunner(overwrite = true).run(mockk(relaxed = true))

        verify(exactly = 1) { poolReader.fetchPoolLiquidity(any()) }
        verify(exactly = 1) { pairConfigService.updatePriceImpactEstPct(pair.id, any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 12: liquidez nula na pool → priceImpactEstPct = 0.005 (fallback)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 12 - pool sem liquidez deve gravar priceImpactEstPct de fallback 0-005`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.005"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        every { poolReader.fetchDexPrice(any()) } returns null

        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updatePriceImpactEstPct(pair.id, BigDecimal("0.005")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 13: liquidez real → priceImpactEstPct calculado e dentro dos bounds
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 13 - liquidez real deve produzir priceImpactEstPct calculado entre floor e cap`() {
        val pair = makePair(
            selfArbThresholdPct = BigDecimal("0.02"),
            cexBalanceBufferPct = BigDecimal("1.005"),
            tradeSizeUsd        = BigDecimal("500"),
        )
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        // Pool com liquidez real (ETH/USDC V4)
        every { poolReader.fetchPoolLiquidity(any()) } returns BigInteger("5000000000000000000000")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("2000")

        val capturedImpact = slot<BigDecimal>()
        every { pairConfigService.updatePriceImpactEstPct(pair.id, capture(capturedImpact)) } just Runs

        buildRunner().run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updatePriceImpactEstPct(pair.id, any()) }
        val impact = capturedImpact.captured
        // deve estar entre floor (0.0001) e cap (0.01)
        assertThat(impact).isGreaterThanOrEqualTo(BigDecimal("0.0001"))
        assertThat(impact).isLessThanOrEqualTo(BigDecimal("0.01"))
        // não deve ser o fallback (0.005) — pool tem liquidez real
        assertThat(impact).isNotEqualByComparingTo(BigDecimal("0.005"))
    }
}
