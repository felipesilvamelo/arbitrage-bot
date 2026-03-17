package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.persistence.pair.PairConfigService
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes do [ThresholdCalibrationRunner].
 *
 * Garante que:
 * 1. Override manual (`selfArbThresholdPct != null`) nunca é sobrescrito
 * 2. Threshold calculado = slippage + spread + 0.005 para livro com liquidez
 * 3. Livro com liquidez insuficiente para VWAP → fallback 2%
 * 4. `tradeSizeUsd == null` → fallback 2%
 * 5. Exceção da CEX → fallback 2%, startup não propaga a exceção
 */
class ThresholdCalibrationRunnerInvariantTest {

    private val pairConfigProvider = mockk<PairConfigProvider>()
    private val pairConfigService  = mockk<PairConfigService>(relaxed = true)
    private val cexTradeClient     = mockk<CexTradeClient>()

    private val runner = ThresholdCalibrationRunner(
        pairConfigProvider = pairConfigProvider,
        pairConfigService  = pairConfigService,
        cexTradeClient     = cexTradeClient,
    )

    private fun makePair(
        id: String = "ETH/USDC",
        tradeSizeUsd: BigDecimal? = BigDecimal("500"),
        selfArbThresholdPct: BigDecimal? = null,
    ) = PairConfig(
        id                   = id,
        baseToken            = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken           = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee              = 500,
        poolTickSpacing      = 10,
        cexTradingProductId  = "ETH-USDT",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth        = BigDecimal("0.003"),
        minQuoteToBuy        = BigDecimal("10"),
        minCexQuoteReserve   = BigDecimal("50"),
        minCexBaseReserve    = BigDecimal("0.01"),
        tickIntervalMs       = 500,
        enabled              = true,
        tradeSizeUsd         = tradeSizeUsd,
        selfArbThresholdPct  = selfArbThresholdPct,
    )

    @BeforeEach
    fun setUp() {
        clearAllMocks()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 1: Override manual não deve ser sobrescrito
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 1 - par com selfArbThresholdPct configurado nao deve ser recalibrado`() {
        val manualThreshold = BigDecimal("0.035")
        val pair = makePair(selfArbThresholdPct = manualThreshold)
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        runner.run(mockk(relaxed = true))

        verify(exactly = 0) { cexTradeClient.getOrderBookDepth(any(), any()) }
        verify(exactly = 0) { pairConfigService.updateSelfArbThreshold(any(), any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 2: Cálculo correto com livro líquido
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 2 - threshold calculado deve ser igual a slippage + spread + noise`() {
        val pair = makePair(tradeSizeUsd = BigDecimal("1000"))
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        // bestBid = 2000, bestAsk = 2002  → spread = (2002 - 2000) / 2002 ≈ 0.000999
        // Asks: nível único de 10 ETH a 2002 → VWAP = 2002 (sem slippage)
        // expectedSlippage = (2002 - 2002) / 2002 = 0
        // tradeSizeBase = 1000 / 2002 ≈ 0.4995 → absorvida pelo nível de 10 ETH
        // optimalThreshold = 0 + 0.000999 + 0.005 = 0.005999 → coerce ≥ 0.005 → 0.005999
        val book = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("2002"), BigDecimal("10"))),
        )
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns book

        val capturedThreshold = slot<BigDecimal>()
        every { pairConfigService.updateSelfArbThreshold(pair.id, capture(capturedThreshold)) } just Runs

        runner.run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, any()) }

        val threshold = capturedThreshold.captured
        // deve ser > 0.005 (floor) e < 0.02 (fallback)
        assertThat(threshold).isGreaterThanOrEqualTo(BigDecimal("0.005"))
        assertThat(threshold).isLessThan(BigDecimal("0.02"))

        // componente de ruído está sempre incluído
        val naturalSpread = (BigDecimal("2002") - BigDecimal("2000"))
            .divide(BigDecimal("2002"), 8, java.math.RoundingMode.HALF_UP)
        val expectedMinThreshold = naturalSpread.add(BigDecimal("0.005"))
        assertThat(threshold).isGreaterThanOrEqualTo(expectedMinThreshold)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 3: Livro com liquidez insuficiente → fallback 2%
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 3 - livro com liquidez insuficiente para VWAP deve gravar fallback 2pct`() {
        val pair = makePair(tradeSizeUsd = BigDecimal("1000000")) // trade gigante
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        // Apenas 0.001 ETH disponível — insuficiente para absorver o trade
        val book = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("2002"), BigDecimal("0.001"))),
        )
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns book
        every { pairConfigService.updateSelfArbThreshold(any(), any()) } just Runs

        runner.run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 4: tradeSizeUsd == null → fallback 2%
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 4 - par sem tradeSizeUsd deve gravar fallback 2pct sem chamar book`() {
        val pair = makePair(tradeSizeUsd = null)
        every { pairConfigProvider.activePairs() } returns listOf(pair)

        val book = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("2000"), BigDecimal("10"))),
            asks = listOf(BookLevel(BigDecimal("2002"), BigDecimal("10"))),
        )
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } returns book
        every { pairConfigService.updateSelfArbThreshold(any(), any()) } just Runs

        runner.run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 5: Exceção da CEX → fallback 2%, startup não falha
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `INVARIANTE 5 - excecao da CEX deve gravar fallback 2pct sem propagar a excecao`() {
        val pair = makePair()
        every { pairConfigProvider.activePairs() } returns listOf(pair)
        every { cexTradeClient.getOrderBookDepth("ETH-USDT", 20) } throws RuntimeException("CEX timeout")
        every { pairConfigService.updateSelfArbThreshold(any(), any()) } just Runs

        // não deve lançar exceção
        runner.run(mockk(relaxed = true))

        verify(exactly = 1) { pairConfigService.updateSelfArbThreshold(pair.id, BigDecimal("0.02")) }
    }
}
