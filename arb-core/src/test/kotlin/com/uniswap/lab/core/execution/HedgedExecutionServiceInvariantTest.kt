package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.rebalance.RebalanceService
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeMetrics
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

class HedgedExecutionServiceInvariantTest {

    private val dex          = mockk<ExecutionService>()
    private val cex          = mockk<CexTradeClient>()
    private val cexInventory = mockk<CexInventoryService>(relaxed = true)
    private val telegram     = mockk<TelegramNotifier>(relaxed = true)
    private val metrics      = mockk<ArbitrageMetrics>(relaxed = true)
    private val hedgeRepo    = mockk<HedgeRepository>(relaxed = true)
    private val rebalance    = mockk<RebalanceService>(relaxed = true)

    private lateinit var hedgedService: HedgedExecutionService

    private val mockPair = PairConfig(
        id                   = "ETH/USDC",
        baseToken            = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken           = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee              = 500,
        poolTickSpacing      = 10,
        cexTradingProductId  = "ETH-USDC",
        cexPriceFeedProductId = "ETH-USDC",
        gasReserveEth        = BigDecimal("0.01"),
        minQuoteToBuy        = BigDecimal("10"),
        minCexQuoteReserve   = BigDecimal("20"),
        minCexBaseReserve    = BigDecimal("0.005"),
        tickIntervalMs       = 500L,
        cexBaseDecimals      = 6,
        enabled              = true,
    )

    private val mockHedgeEntry = HedgeEntry(
        id            = HedgeEntryId.generate(),
        pair          = "ETH/USDC",
        clientOrderId = "testorder",
        cexOrderId    = null,
        direction     = TradeDirection.DEX_SELL,
        sizeBase      = BigDecimal("5.0"),
        filled        = false,
        filledSize    = null,
        avgFillPrice  = null,
        createdAt     = Instant.now(),
        resolvedAt    = null,
    )

    private val mockCexOrderResult = CexOrderResult(
        orderId      = "cex-order-123",
        filled       = true,
        filledSize   = BigDecimal("5.0"),
        filledValue  = BigDecimal("22.40"),
        avgFillPrice = BigDecimal("4.48"),
        fee          = BigDecimal("0.011"),
    )

    @BeforeEach
    fun setup() {
        hedgedService = HedgedExecutionService(
            dex          = dex,
            cex          = cex,
            cexInventory = cexInventory,
            telegram     = telegram,
            metrics      = metrics,
            hedgeRepo    = hedgeRepo,
            rebalance    = rebalance,
        )
        every { hedgeRepo.save(any()) } returns mockHedgeEntry
    }

    /**
     * Invariante 4 — CEX nunca executada se DEX falhar.
     */
    @Test
    fun `cex placeMarketOrder never called when dex fails`() {
        every { dex.executePairTrade(any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = false, revertReason = "revert test")

        val result = hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.50"),
            cexAsk            = BigDecimal("4.55"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.55"),
        )

        assertThat(result.success).isFalse()
        verify { cex wasNot Called }
    }

    /**
     * Invariante 5 — Sizing exato sem buffer (5.0 × 4.48 = 22.40 exato).
     * DEX_SELL → cexSide = "BUY" → quoteSize = amount × expectedFillPrice (sem ×1.01)
     */
    @Test
    fun `cex buy order uses exact amount times expectedFillPrice without buffer`() {
        val quoteSizeSlot = slot<BigDecimal>()

        every {
            dex.executePairTrade(any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        every {
            cex.placeMarketOrder(
                any(), eq("BUY"), isNull(), capture(quoteSizeSlot), any()
            )
        } returns mockCexOrderResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,  // cexSide = "BUY"
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.60"),
            cexAsk            = BigDecimal("4.50"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.48"),
        )

        // 5.0 × 4.48 = 22.40 exato — sem ×1.01
        assertThat(quoteSizeSlot.captured)
            .isEqualByComparingTo(BigDecimal("22.40"))
    }

    /**
     * Invariante 6 — Ordem estrita: DEX executa antes de CEX.
     */
    @Test
    fun `dex executes before cex in strict order`() {
        every {
            dex.executePairTrade(any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        every {
            cex.placeMarketOrder(any(), any(), any(), any(), any())
        } returns mockCexOrderResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_BUY,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.30"),
            cexAsk            = BigDecimal("4.50"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.48"),
        )

        // DEX foi chamada antes da CEX
        verifyOrder {
            dex.executePairTrade(any(), any(), any(), any(), any())
            cex.placeMarketOrder(any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 7 — P&L calculado é matematicamente correto para DEX_SELL.
     *
     * Cenário DEX_SELL (vende no DEX, compra na CEX):
     *   amount    = 5.0 ETH
     *   dexPrice  = 4.60 USDC/ETH
     *   cexFill   = 4.40 USDC/ETH (comprou mais barato na CEX)
     *   poolFee   = 500 (0.05%)
     *   gasCost   ≈ ~$0 (gas em wei muito baixo no mock)
     *
     * P&L esperado:
     *   DEX recebeu = 5.0 × 4.60 × (1 - 0.0005) = $22.9885
     *   CEX pagou   = filledValue + fee = 22.00 + 0.011 = $22.011
     *   gasCost     ≈ $0 (gas em wei muito baixo no mock)
     *   netProfit   = 22.9885 - 22.011 - ~0 ≈ $0.9775
     *
     * Assert: netProfit > 0 e dentro do range esperado
     */
    @Test
    fun `PnL calculado e positivo e matematicamente correto para DEX_SELL`() {
        every {
            dex.executePairTrade(any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        val cexSellResult = CexOrderResult(
            orderId      = "cex-sell-001",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("22.00"),  // 5.0 × 4.40
            avgFillPrice = BigDecimal("4.40"),
            fee          = BigDecimal("0.011"),
        )

        every {
            cex.placeMarketOrder(any(), eq("BUY"), isNull(), any(), any())
        } returns cexSellResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.39") to BigDecimal("4.41"))

        val result = hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.60"),
            cexAsk            = BigDecimal("4.41"),
            cexBid            = BigDecimal("4.39"),
            expectedFillPrice = BigDecimal("4.40"),
        )

        assertThat(result.success).isTrue()
        assertThat(result.netProfitUsd)
            .`as`("netProfit deve ser positivo")
            .isGreaterThan(BigDecimal.ZERO)
        assertThat(result.netProfitUsd)
            .`as`("netProfit dentro do range esperado (~\$0.97)")
            .isBetween(BigDecimal("0.90"), BigDecimal("1.10"))
    }

    /**
     * Invariante 8 — P&L calculado é matematicamente correto para DEX_BUY.
     *
     * Cenário DEX_BUY (compra no DEX, vende na CEX):
     *   amount    = 5.0 ETH
     *   dexPrice  = 4.30 USDC/ETH (DEX está barato)
     *   cexFill   = 4.50 USDC/ETH (vendeu mais caro na CEX)
     *   poolFee   = 500 (0.05%)
     *
     * P&L esperado:
     *   DEX pagou     = 5.0 × 4.30 × (1 + 0.0005) = $21.5108
     *   CEX recebeu   = filledValue - fee = 22.50 - 0.011 = $22.489
     *   netProfit     = 22.489 - 21.5108 - ~0 ≈ $0.978
     *
     * Assert: netProfit > 0
     */
    @Test
    fun `PnL calculado e positivo e matematicamente correto para DEX_BUY`() {
        every {
            dex.executePairTrade(any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xdef")

        val cexBuyResult = CexOrderResult(
            orderId      = "cex-buy-001",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("22.50"),  // 5.0 × 4.50
            avgFillPrice = BigDecimal("4.50"),
            fee          = BigDecimal("0.011"),
        )

        every {
            cex.placeMarketOrder(any(), eq("SELL"), any(), isNull(), any())
        } returns cexBuyResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.49") to BigDecimal("4.51"))

        val result = hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_BUY,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.30"),
            cexAsk            = BigDecimal("4.51"),
            cexBid            = BigDecimal("4.49"),
            expectedFillPrice = BigDecimal("4.50"),
        )

        assertThat(result.success).isTrue()
        assertThat(result.netProfitUsd)
            .`as`("netProfit DEX_BUY deve ser positivo")
            .isGreaterThan(BigDecimal.ZERO)
    }

    /**
     * Invariante 9 — Self-arbitrage detectado quando fill é muito melhor que o mercado atual.
     *
     * Cenário: fill de $3.92 quando mercado atual é $4.50 — divergência de ~14.3%
     * Isso replica o trade real que causou self-arbitrage em produção.
     *
     * Assert: detectSelfArbitrage retorna true e alerta Telegram é enviado
     */
    @Test
    fun `self-arbitrage detectado quando fill diverge mais de 2 porcento do mercado`() {
        // Mercado atual: ask = 4.50
        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.49") to BigDecimal("4.50"))

        val suspiciousFill = CexOrderResult(
            orderId      = "suspicious-fill",
            filled       = true,
            filledSize   = BigDecimal("7.66"),
            filledValue  = BigDecimal("30.02"),
            avgFillPrice = BigDecimal("3.919"),  // fill muito melhor que mercado atual de 4.50
            fee          = BigDecimal("0.015"),
        )

        val selfArbDetected = hedgedService.detectSelfArbitrage(
            pair      = mockPair,
            cexResult = suspiciousFill,
            direction = TradeDirection.DEX_SELL,  // comprou na CEX
        )

        assertThat(selfArbDetected)
            .`as`("self-arbitrage deve ser detectado quando fill diverge 14% do mercado")
            .isTrue()

        // Alerta Telegram deve ter sido enviado
        verify {
            telegram.sendTradeNotification(
                side     = match { it.startsWith("SELF_ARB_ALERT") },
                amount   = any(),
                deltaUsd = any(),
                totalUsd = any(),
                txHash   = any(),
            )
        }
    }

    /**
     * Invariante 10 — Fill legítimo não dispara falso positivo de self-arbitrage.
     *
     * Cenário: fill de $4.48 quando mercado atual é $4.50 — divergência de 0.44% (dentro do threshold de 2%)
     *
     * Assert: detectSelfArbitrage retorna false
     */
    @Test
    fun `self-arbitrage nao detectado para fill legitimo dentro do threshold`() {
        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.49") to BigDecimal("4.50"))

        val legitimateFill = CexOrderResult(
            orderId      = "legitimate-fill",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("22.40"),
            avgFillPrice = BigDecimal("4.48"),  // apenas 0.44% abaixo do mercado
            fee          = BigDecimal("0.011"),
        )

        val selfArbDetected = hedgedService.detectSelfArbitrage(
            pair      = mockPair,
            cexResult = legitimateFill,
            direction = TradeDirection.DEX_SELL,
        )

        assertThat(selfArbDetected)
            .`as`("fill legítimo com 0.44% de divergência não deve acionar self-arb alert")
            .isFalse()

        verify(exactly = 0) {
            telegram.sendTradeNotification(
                side = match { it.startsWith("SELF_ARB_ALERT") },
                any(), any(), any(), any()
            )
        }
    }

    /**
     * Invariante 11 — Retry CEX usa mesmo expectedFillPrice sem buffer.
     *
     * Verifica que a segunda tentativa da CEX também não aplica buffer.
     * Primeira tentativa falha, segunda tem sucesso.
     * quoteSize em ambas deve ser amount × expectedFillPrice (sem ×1.01).
     */
    @Test
    fun `retry cex usa mesmo expectedFillPrice sem buffer`() {
        every {
            dex.executePairTrade(any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        val quoteSizes = mutableListOf<BigDecimal>()

        // Primeira tentativa falha, segunda tem sucesso
        every {
            cex.placeMarketOrder(any(), eq("BUY"), isNull(), capture(quoteSizes), any())
        } throws RuntimeException("CEX timeout") andThen mockCexOrderResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.60"),
            cexAsk            = BigDecimal("4.55"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.48"),
        )

        // Ambas as tentativas devem usar 5.0 × 4.48 = 22.40 (sem buffer)
        assertThat(quoteSizes).allSatisfy { quoteSize ->
            assertThat(quoteSize)
                .`as`("quoteSize deve ser 22.40 (5.0 × 4.48) em todas as tentativas")
                .isEqualByComparingTo(BigDecimal("22.40"))
        }
    }
}
