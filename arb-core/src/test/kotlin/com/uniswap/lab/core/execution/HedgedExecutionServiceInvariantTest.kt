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
}
