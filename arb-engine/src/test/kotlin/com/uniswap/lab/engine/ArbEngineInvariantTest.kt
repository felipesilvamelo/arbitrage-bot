package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.*
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.inventory.PairInventoryService
import com.uniswap.lab.core.inventory.SharedUsdcReserve
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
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
import java.math.BigInteger

class ArbEngineInvariantTest {

    private val execution     = mockk<ExecutionService>(relaxed = true)
    private val poolReader    = mockk<PoolStateReader>(relaxed = true)
    private val hedged        = mockk<HedgedExecutionService>(relaxed = true)
    private val cexInventory  = mockk<CexInventoryService>(relaxed = true)
    private val priceFeed     = mockk<OkxPriceFeed>(relaxed = true)
    private val dexFeed       = mockk<UniswapDexPriceFeed>(relaxed = true)
    private val metrics       = mockk<ArbitrageMetrics>(relaxed = true)
    private val telegram      = mockk<TelegramNotifier>(relaxed = true)
    private val objectMapper  = ObjectMapper()
    private val cex           = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider = mockk<CexFeeProvider>(relaxed = true)

    private val pair = PairConfig(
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
        tradeSizeUsd          = BigDecimal("22.50"),
        cexBaseDecimals       = 6,
        enabled               = true,
    )

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    private lateinit var sharedUsdc: SharedUsdcReserve
    private lateinit var pairInventory: PairInventoryService
    private lateinit var engine: ArbEngine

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
        engine = ArbEngine(
            pair                    = pair,
            execution               = execution,
            poolReader              = poolReader,
            hedged                  = hedged,
            pairInventory           = pairInventory,
            cexInventory            = cexInventory,
            priceFeed               = priceFeed,
            dexFeed                 = dexFeed,
            metrics                 = metrics,
            telegram                = telegram,
            objectMapper            = objectMapper,
            cexFeeProvider          = cexFeeProvider,
            cex                     = cex,
            cooldownBetweenTradesMs = 0L,
            gasPriceGwei            = 0.1,
            loggingConfig           = ArbitrageLoggingConfig(skipLogsEnabled = false),
        )
        every { cexFeeProvider.getTakerFeeRate() } returns BigDecimal("0.0005")
    }

    /**
     * Invariante 1 — Mid-price lucrativo mas Bid/Ask real negativo → trade rejeitado.
     *
     * Cenário:
     *   dexPrice  = 4.50
     *   cexBid    = 4.42  (recebemos ao vender na CEX)
     *   cexAsk    = 5.18  (pagamos ao comprar na CEX)
     *   cexMid    = (4.42 + 5.18) / 2 = 4.80
     *
     * TradeDirection.from(mid=4.80, dex=4.50) → DEX_BUY (mid > dex)
     * Para DEX_BUY: spread = cexBid - dexPrice = 4.42 - 4.50 = -0.08 → NEGATIVO
     *
     * Mesmo que o mid-price sugerisse lucro de ~6%,
     * o bid real de 4.42 < dexPrice de 4.50 → sem arbitragem real.
     * Assert: hedged.executePairHedgedTrade NUNCA é invocado.
     */
    @Test
    fun `trade rejeitado quando spread negativo com bid-ask real mesmo que mid seja lucrativo`() {
        // mid = (4.42 + 5.18)/2 = 4.80, mas cexAsk = 5.18 > dexPrice=4.50 → spread negativo
        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("4.42"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("5.18"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.50")

        engine.evaluate()

        verify { hedged wasNot Called }
    }

    /**
     * Invariante 2 — Book raso → trade rejeitado.
     *
     * tradeSizeUsd = $22.50, dexPrice = 4.30 → tradeSizeBase ≈ 5.23 ETH
     * book.asks = [BookLevel(4.50, 2.0)] → apenas 2 ETH disponíveis dentro de 10bps
     * maxSafeSize ≈ 2.0 < tradeSizeBase → book raso, trade rejeitado
     */
    @Test
    fun `trade rejeitado quando book raso para o trade size`() {
        // Spread positivo mas liquidez insuficiente dentro de 10bps
        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("4.60"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.50"), BigDecimal("0.5"))),  // só 0.5 ETH
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth
        // dexPrice > cexBid (4.65 > 4.60) → DEX_SELL direção, spread = (4.65-4.50)/4.50 > 0
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.65")

        engine.evaluate()

        verify { hedged wasNot Called }
    }

    /**
     * Invariante 3 — Sem CEX_BUY_BUFFER no sizing (5.0 × 4.50 = 22.50 exato).
     *
     * Verifica que computeMaxTradeSizeForSlippage retorna tamanho correto
     * e que não há multiplicação por buffer nos níveis do book.
     */
    @Test
    fun `computeMaxTradeSizeForSlippage retorna liquidez disponivel dentro do limite de slippage`() {
        val bookDepth = OrderBookDepth(
            bids = emptyList(),
            asks = listOf(
                BookLevel(BigDecimal("4.50"), BigDecimal("3.0")),
                BookLevel(BigDecimal("4.501"), BigDecimal("2.0")),  // dentro de 10bps de 4.50
                BookLevel(BigDecimal("4.52"), BigDecimal("10.0")), // fora de 10bps
            ),
        )

        val maxSize = pairInventory.computeMaxTradeSizeForSlippage(
            bookDepth      = bookDepth,
            direction      = TradeDirection.DEX_SELL,
            maxSlippageBps = 10,
        )

        // 10bps de 4.50 = 0.0045, limite = 4.5045
        // 4.50 ≤ 4.5045 ✓, 4.501 ≤ 4.5045 ✓, 4.52 > 4.5045 ✗
        // Disponível: 3.0 + 2.0 = 5.0
        assertThat(maxSize).isEqualByComparingTo(BigDecimal("5.0"))
    }
}
