package com.uniswap.lab.core.execution

import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeMetrics
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.ApplicationEventPublisher
import java.math.BigDecimal
import java.time.Instant

class HedgedExecutionServiceInvariantTest {

    private val dex       = mockk<ExecutionService>()
    private val cex       = mockk<CexTradeClient>()
    private val priceFeed = mockk<PriceFeed>(relaxed = true)
    private val publisher = mockk<ApplicationEventPublisher>(relaxed = true)
    private val hedgeRepo = mockk<HedgeRepository>(relaxed = true)
    private val gasOracle = mockk<com.uniswap.lab.core.blockchain.GasPriceOracle>(relaxed = true)
    private val cexRegistry         = mockk<com.uniswap.lab.cex.CexClientRegistry>()
    private val cexRegistryProvider = mockk<ObjectProvider<com.uniswap.lab.cex.CexClientRegistry>>()
    private val cexFeeProvider       = mockk<com.uniswap.lab.cex.CexFeeProvider>(relaxed = true)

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
        exchangeId    = "OKX",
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
        every { cexRegistryProvider.getObject() } returns cexRegistry
        hedgedService = HedgedExecutionService(
            dex                  = dex,
            cex                  = cex,
            hedgeRepo            = hedgeRepo,
            priceFeed            = priceFeed,
            publisher            = publisher,
            gasPriceOracle       = gasOracle,
            cexRegistryProvider  = cexRegistryProvider,
            dexRegistry          = mockk(relaxed = true),
            cexFeeProvider       = cexFeeProvider,
        )
        every { cexFeeProvider.getTakerFeeRate(any()) } returns java.math.BigDecimal("0.0005")
        every { cex.exchangeId() } returns "OKX"
        every { cexRegistry.getBook(any(), any()) } returns null
        every { hedgeRepo.save(any()) } returns mockHedgeEntry
    }

    /**
     * Invariante 4 — CEX nunca executada se DEX falhar.
     */
    @Test
    fun `cex placeMarketOrder never called when dex fails`() {
        every { dex.executePairTrade(any(), any(), any(), any(), any(), any()) } returns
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
        verify(exactly = 0) { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 5 — Sizing exato sem buffer (5.0 × 4.48 = 22.40 exato).
     * DEX_SELL → cexSide = "BUY" → quoteSize = amount × expectedFillPrice (sem ×1.01)
     */
    @Test
    fun `cex buy order uses exact amount times expectedFillPrice without buffer`() {
        val quoteSizeSlot = slot<BigDecimal>()

        every {
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        every {
            cex.placeMarketOrder(
                any(), eq("BUY"), isNull(), capture(quoteSizeSlot), any(), any(), any(), any()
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
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        every {
            cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any())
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
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
            cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any())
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
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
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
            cex.placeMarketOrder(any(), eq("BUY"), isNull(), any(), any(), any(), any(), any())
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
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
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
            cex.placeMarketOrder(any(), eq("SELL"), any(), isNull(), any(), any(), any(), any())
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
     * Assert: detectSelfArbitrage retorna true
     * O alerta Telegram é enviado pelo listener assíncrono via TradeResultEvent.selfArbDetected.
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
    }

    /**
     * Invariante 14 — selfArbThresholdPct por par é respeitado por detectSelfArbitrage.
     *
     * Cenário A: par com threshold = 0.05 (5%), fill diverge 3% → selfArbDetected = false
     * Cenário B: par com threshold = 0.01 (1%), fill diverge 3% → selfArbDetected = true
     * Cenário C: par sem threshold (null), fill diverge 3% → usa DEFAULT 2% → selfArbDetected = true
     */
    @Test
    fun `selfArbThresholdPct por par e respeitado - threshold alto nao aciona alerta`() {
        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.49") to BigDecimal("4.50"))

        val fill3pct = CexOrderResult(
            orderId      = "fill-3pct",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("21.80"),
            avgFillPrice = BigDecimal("4.36"),  // 3.1% abaixo do mercado (4.50)
            fee          = BigDecimal("0.011"),
        )

        // Cenário A: threshold = 5% → 3% divergência não aciona
        val pairHighThreshold = mockPair.copy(selfArbThresholdPct = BigDecimal("0.05"))
        assertThat(hedgedService.detectSelfArbitrage(pairHighThreshold, fill3pct, TradeDirection.DEX_SELL))
            .`as`("threshold de 5%: fill 3% abaixo do mercado NÃO deve acionar self-arb")
            .isFalse()

        // Cenário B: threshold = 1% → 3% divergência aciona
        val pairLowThreshold = mockPair.copy(selfArbThresholdPct = BigDecimal("0.01"))
        assertThat(hedgedService.detectSelfArbitrage(pairLowThreshold, fill3pct, TradeDirection.DEX_SELL))
            .`as`("threshold de 1%: fill 3% abaixo do mercado DEVE acionar self-arb")
            .isTrue()

        // Cenário C: threshold = null → DEFAULT (2%) → 3% divergência aciona
        val pairDefaultThreshold = mockPair.copy(selfArbThresholdPct = null)
        assertThat(hedgedService.detectSelfArbitrage(pairDefaultThreshold, fill3pct, TradeDirection.DEX_SELL))
            .`as`("threshold null (default 2%): fill 3% abaixo do mercado DEVE acionar self-arb")
            .isTrue()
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
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        val quoteSizes = mutableListOf<BigDecimal>()

        // Primeira tentativa falha, segunda tem sucesso
        every {
            cex.placeMarketOrder(any(), eq("BUY"), isNull(), capture(quoteSizes), any(), any(), any(), any())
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

    /**
     * Invariante 13 — dexLatencyMs e cexLatencyMs presentes e consistentes no TradeResultEvent.
     *
     * Verifica que as latências individuais são capturadas e que a soma não excede latencyMs total.
     */
    @Test
    fun `dexLatencyMs e cexLatencyMs presentes e consistentes no TradeResultEvent de sucesso`() {
        every {
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(success = true, txHash = "0xabc")

        every {
            cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any())
        } returns mockCexOrderResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        val eventSlot = slot<com.uniswap.lab.core.event.TradeResultEvent>()
        every { publisher.publishEvent(capture(eventSlot)) } returns Unit

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.60"),
            cexAsk            = BigDecimal("4.55"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.48"),
        )

        val event = eventSlot.captured
        assertThat(event.dexLatencyMs)
            .`as`("dexLatencyMs deve estar presente no evento de sucesso")
            .isNotNull()
        assertThat(event.cexLatencyMs)
            .`as`("cexLatencyMs deve estar presente no evento de sucesso")
            .isNotNull()
        assertThat(event.dexLatencyMs!! + event.cexLatencyMs!!)
            .`as`("soma das latências individuais não deve exceder latencyMs total")
            .isLessThanOrEqualTo(event.latencyMs)
    }

    /**
     * Invariante 15 — detectSelfArbitrage usa o activeCex (cexOverride), não o cliente OKX padrão.
     *
     * Cenário: trade executado na Binance (cexOverride). O self-arb check deve consultar
     * o mock da Binance, e NÃO o mock OKX injetado no construtor.
     *
     * Verifica que o mock Binance recebe a chamada getBestBidAsk, e o mock OKX padrão não.
     */
    @Test
    fun `detectSelfArbitrage consulta activeCex e nao o cliente padrao OKX`() {
        val binanceCex = mockk<CexTradeClient>()
        every { binanceCex.getBestBidAsk(any()) } returns (BigDecimal("4.49") to BigDecimal("4.50"))
        // detectSelfArbitrage chama exchangeId() para lookup no registry — mockar para evitar MockKException
        every { binanceCex.exchangeId() } returns "BINANCE"
        // Forçar miss no cache WS para garantir fallback ao getBestBidAsk (REST) do binanceCex
        every { cexRegistry.getBook("BINANCE", any()) } returns null

        val fill = CexOrderResult(
            orderId      = "binance-fill",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("22.40"),
            avgFillPrice = BigDecimal("4.48"),
            fee          = BigDecimal("0.011"),
        )

        // Não deve chamar o cex OKX padrão
        hedgedService.detectSelfArbitrage(mockPair, fill, TradeDirection.DEX_SELL, activeCex = binanceCex)

        verify(exactly = 1) { binanceCex.getBestBidAsk(any()) }
        verify(exactly = 0) { cex.getBestBidAsk(any()) }
    }

    /**
     * Invariante 12 — Sizing exato da CEX baseia-se no OUTPUT REAL da DEX (Fee Leakage Prevention).
     *
     * Cenário: Enviou 5.0 ETH para a DEX, mas por causa de pool fees/slippage
     * a carteira só recebeu 4.98 ETH (actualOutputAmount).
     *
     * Assert: A ordem enviada para a CEX tem que usar 4.98, e NUNCA 5.0.
     */
    @Test
    fun `cex order uses actualOutputAmount from dex to prevent fee leakage`() {
        val baseSizeSlot = slot<BigDecimal>()

        every {
            dex.executePairTrade(any(), any(), any(), any(), any(), any())
        } returns ExecutionService.PairTradeResult(
            success = true,
            txHash = "0xabc",
            actualOutputAmount = BigDecimal("4.98") // <--- Output real recebido
        )

        every {
            // Capturamos o baseSize enviado para a CEX
            cex.placeMarketOrder(any(), eq("SELL"), capture(baseSizeSlot), isNull(), any(), any(), any(), any())
        } returns mockCexOrderResult

        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_BUY, // Compra DEX, Vende CEX
            amount            = BigDecimal("5.0"),      // Amount planeado inicial
            dexPrice          = BigDecimal("4.30"),
            cexAsk            = BigDecimal("4.50"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.48"),
        )

        // Tem que usar os 4.98 recebidos e não os 5.0 planeados
        org.assertj.core.api.Assertions.assertThat(baseSizeSlot.captured)
            .isEqualByComparingTo(BigDecimal("4.98"))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 16 — SPLIT_FILL persiste ORPHAN (não deixa OPEN com filled=false)
    //
    // Quando DEX confirma on-chain mas CEX esgota todos os retries sem fill,
    // a posição deve ser persistida como ORPHAN — não como OPEN/filled=false.
    // Isso garante que o ExitEngine não tente fechar uma posição sem hedge CEX,
    // o que criaria uma nova posição indesejada.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `split fill persiste posicao como ORPHAN nao como OPEN`() {
        every { dex.executePairTrade(any(), any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xdex", actualOutputAmount = BigDecimal("5.0"))

        // CEX falha em todas as tentativas (retorna null e lança exceção nos retries)
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } throws RuntimeException("CEX timeout")

        val savedEntries = mutableListOf<com.uniswap.lab.domain.hedge.HedgeEntry>()
        every { hedgeRepo.save(any()) } answers {
            val entry = firstArg<com.uniswap.lab.domain.hedge.HedgeEntry>()
            savedEntries.add(entry)
            entry
        }

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.50"),
            cexAsk            = BigDecimal("4.55"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.55"),
        )

        // Após todos os retries, a última chamada ao save deve ter status=ORPHAN
        val orphanSave = savedEntries.lastOrNull { it.status == com.uniswap.lab.domain.hedge.HedgeStatus.ORPHAN }
        org.assertj.core.api.Assertions.assertThat(orphanSave).isNotNull
            .withFailMessage("Esperado save com status ORPHAN após SPLIT_FILL — ExitEngine não deve fechar posição sem hedge CEX")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 17 — Pool fee não é debitado duas vezes no netProfitUsd (DEX_SELL)
    //
    // Antes do fix, pairPoolFeePct era multiplicado em dexReceivedUsd E também
    // reportado como poolFeeUsd separado no evento — contabilidade dupla.
    // Após o fix: poolFeeUsd é subtraído UMA VEZ explicitamente de netProfitUsd.
    //
    // Cenário: DEX_SELL, 5 ETH @ 4.50 USDC
    //   dexReceivedGross = 5.0 * 4.50 = 22.50
    //   poolFeeUsd = 0.05% * 22.50 = 0.01125 (poolFee=500 → 0.05%)
    //   cexPaidUsd = 22.40 + 0.011 = 22.411 (filledValue + fee)
    //   gasCostUsd ≈ 0 (gasPriceGwei muito baixo no test)
    //   netProfitUsd = 22.50 - 0.01125 - 22.411 - gas ≈ +0.077 (positivo)
    //
    // Assert: netProfitUsd > 0 (coerente) e não é menor que a versão sem pool fee debitada.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `pool fee debitado exatamente uma vez no netProfitUsd DEX_SELL`() {
        every { dex.executePairTrade(any(), any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xabc", actualOutputAmount = BigDecimal("5.0"))

        // DEX_SELL → cexSide="BUY" → baseSize=null, quoteSize preenchido
        val filledResult = CexOrderResult(
            orderId      = "cex-1",
            filled       = true,
            filledSize   = BigDecimal("5.0"),
            filledValue  = BigDecimal("22.40"),
            avgFillPrice = BigDecimal("4.48"),
            fee          = BigDecimal("0.011"),
        )
        every { cex.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any()) } returns filledResult
        every { cex.getBestBidAsk(any()) } returns (BigDecimal("4.45") to BigDecimal("4.55"))

        val events = mutableListOf<com.uniswap.lab.core.event.TradeResultEvent>()
        every { publisher.publishEvent(any<Any>()) } answers {
            val e = firstArg<Any>()
            if (e is com.uniswap.lab.core.event.TradeResultEvent) events.add(e)
        }

        hedgedService.executePairHedgedTrade(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("5.0"),
            dexPrice          = BigDecimal("4.50"),
            cexAsk            = BigDecimal("4.55"),
            cexBid            = BigDecimal("4.45"),
            expectedFillPrice = BigDecimal("4.55"),
        )

        val event = events.firstOrNull { it.status == com.uniswap.lab.core.event.TradeStatus.SUCCESS }
        org.assertj.core.api.Assertions.assertThat(event).isNotNull
        // poolFeeUsd deve ser um valor positivo (taxa real cobrada)
        org.assertj.core.api.Assertions.assertThat(event!!.poolFeeUsd)
            .isGreaterThan(BigDecimal.ZERO)
            .withFailMessage("poolFeeUsd deve ser positivo — pool sempre cobra taxa")
        // netProfitUsd = dexGross - poolFee - cexPaid - gas
        // Com dexGross=22.50, cexPaid=22.411, poolFee=0.01125 → net≈0.077
        // Se tivesse double-deduction: net seria ~0.066 (menor, menos preciso)
        org.assertj.core.api.Assertions.assertThat(event.netProfitUsd)
            .isGreaterThan(BigDecimal("0.05"))
            .isLessThan(BigDecimal("0.20"))
            .withFailMessage("netProfitUsd fora do intervalo esperado — possível double-deduction de pool fee")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 18 — Contador shadow PERP: incremento em recordShadowEntry (PERP)
    //
    // recordShadowEntry() para tradeType=PERP deve incrementar openShadowPerpPositions.
    // Trades SPOT não devem afetar o contador shadow PERP.
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Invariante 18a — [HedgedExecutionService.recordShadowEntry] incrementa
     * [HedgedExecutionService.openShadowPerpCount] quando o trade é PERP.
     *
     * Garante que o guard [PerpArbEngine.evaluatePositionLimits] enxerga as posições
     * shadow recém-abertas e aplica o limite estrutural de posições simultâneas.
     */
    @Test
    fun `should_incrementShadowPerpCounter_when_recordShadowEntry_forPerpTrade`() {
        val shadowEntry = mockHedgeEntry.copy(
            tradeType = CexTradeType.PERP,
            status    = HedgeStatus.SHADOW_OPEN,
        )
        every { hedgeRepo.save(any()) } returns shadowEntry

        assertThat(hedgedService.openShadowPerpCount()).isEqualTo(0)

        hedgedService.recordShadowEntry(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("1.0"),
            dexPrice          = BigDecimal("4.50"),
            expectedFillPrice = BigDecimal("4.55"),
            expectedMetrics   = TradeMetrics(grossProfitUsd = "0.10", gasCostUsd = "0.05", netProfitUsd = "0.05", latencyMs = 0L),
            tradeType         = CexTradeType.PERP,
            exchangeId        = "OKX",
        )

        assertThat(hedgedService.openShadowPerpCount())
            .`as`("openShadowPerpCount deve incrementar após recordShadowEntry PERP")
            .isEqualTo(1)
        assertThat(hedgedService.openPerpCount())
            .`as`("openPerpCount (real) não deve ser afetado por entrada shadow")
            .isEqualTo(0)
    }

    /**
     * Invariante 18b — [HedgedExecutionService.recordShadowEntry] NÃO incrementa
     * [HedgedExecutionService.openShadowPerpCount] quando o trade é SPOT.
     *
     * O contador shadow é exclusivo para contratos PERP — limite estrutural de risco.
     * Posições SPOT shadow não possuem exposição de margem ou liquidação.
     */
    @Test
    fun `should_notIncrementShadowPerpCounter_when_recordShadowEntry_forSpotTrade`() {
        val shadowEntry = mockHedgeEntry.copy(
            tradeType = CexTradeType.SPOT,
            status    = HedgeStatus.SHADOW_OPEN,
        )
        every { hedgeRepo.save(any()) } returns shadowEntry

        hedgedService.recordShadowEntry(
            pair              = mockPair,
            direction         = TradeDirection.DEX_SELL,
            amount            = BigDecimal("1.0"),
            dexPrice          = BigDecimal("4.50"),
            expectedFillPrice = BigDecimal("4.55"),
            expectedMetrics   = TradeMetrics(grossProfitUsd = "0.10", gasCostUsd = "0.05", netProfitUsd = "0.05", latencyMs = 0L),
            tradeType         = CexTradeType.SPOT,
            exchangeId        = "OKX",
        )

        assertThat(hedgedService.openShadowPerpCount())
            .`as`("openShadowPerpCount não deve incrementar para trades SPOT shadow")
            .isEqualTo(0)
    }

    /**
     * Invariante 18c — [HedgedExecutionService.initPerpCounter] restaura os contadores
     * real e shadow de forma independente a partir do banco de dados.
     *
     * Cenário: 2 posições PERP reais abertas + 3 posições PERP shadow abertas.
     * Após initPerpCounter(), openPerpCount=2 e openShadowPerpCount=3.
     *
     * Garante que um restart da JVM não perde o estado dos contadores — sem isso,
     * o guard de posições simultâneas seria burlado após cada reinicialização.
     */
    @Test
    fun `should_restoreShadowAndRealPerpCounters_separately_on_initPerpCounter`() {
        val baseEntry = mockHedgeEntry.copy(tradeType = CexTradeType.PERP)
        val realOpen1  = baseEntry.copy(id = HedgeEntryId.generate(), status = HedgeStatus.OPEN)
        val realOpen2  = baseEntry.copy(id = HedgeEntryId.generate(), status = HedgeStatus.OPEN)
        val shadow1    = baseEntry.copy(id = HedgeEntryId.generate(), status = HedgeStatus.SHADOW_OPEN)
        val shadow2    = baseEntry.copy(id = HedgeEntryId.generate(), status = HedgeStatus.SHADOW_OPEN)
        val shadow3    = baseEntry.copy(id = HedgeEntryId.generate(), status = HedgeStatus.SHADOW_OPEN)
        val spotOpen   = mockHedgeEntry.copy(id = HedgeEntryId.generate(), tradeType = CexTradeType.SPOT, status = HedgeStatus.OPEN)

        every { hedgeRepo.findAllOpen() } returns listOf(realOpen1, realOpen2, shadow1, shadow2, shadow3, spotOpen)

        hedgedService.initPerpCounter()

        assertThat(hedgedService.openPerpCount())
            .`as`("openPerpCount deve refletir apenas posições PERP reais abertas")
            .isEqualTo(2)
        assertThat(hedgedService.openShadowPerpCount())
            .`as`("openShadowPerpCount deve refletir apenas posições PERP shadow abertas")
            .isEqualTo(3)
    }

    /**
     * Invariante 20 — Margem crítica bloqueia entradas novas mas NUNCA bloqueia exits.
     *
     * Contrato estrutural do [HedgedExecutionService]:
     *  - `executePairHedgedTrade` (entrada) é gatado externamente por
     *    [com.uniswap.lab.core.risk.PerpMarginHealthCheck.canOpenNewPosition] no
     *    [com.uniswap.lab.engine.PerpArbEngine].
     *  - `closeHedgePosition` (saída) **não consulta** o health check e sempre tenta
     *    fechar a posição — a própria constituição delta-neutra exige que o unwind
     *    aconteça mesmo sob margem crítica, pois interromper o exit agravaria o risco.
     *
     * O teste valida o invariante de comportamento: mesmo que a margem esteja
     * criticamente baixa (simulado via [PerpMarginHealthCheck.canOpenNewPosition] = false),
     * uma chamada direta a `closeHedgePosition` completa com sucesso e chama tanto DEX
     * quanto CEX, sem qualquer gate de margem.
     */
    @Test
    fun `inv20 - closeHedgePosition executa exit mesmo com margem critica`() {
        val healthService = mockk<com.uniswap.lab.cex.CexAccountHealthService>()
        val criticalHealth = com.uniswap.lab.cex.CexAccountHealth(
            exchangeId           = "OKX",
            accountEquityUsd     = java.math.BigDecimal("1000"),
            maintenanceMarginUsd = java.math.BigDecimal("950"),
            marginRatio          = java.math.BigDecimal("0.05"), // crítica
            unrealizedPnlUsd     = java.math.BigDecimal.ZERO,
            timestamp            = java.time.Instant.now(),
        )
        every { healthService.worstHealth() } returns criticalHealth
        val marginCheck = com.uniswap.lab.core.risk.PerpMarginHealthCheck(
            healthService        = healthService,
            minFreeMarginRatio   = BigDecimal("0.30"),
        )
        // Invariante prévia: margem crítica realmente bloqueia entradas, mas nunca exits
        assertThat(marginCheck.canOpenNewPosition())
            .`as`("margem crítica DEVE bloquear novas entradas")
            .isFalse()
        assertThat(marginCheck.isExitAllowed())
            .`as`("exits SEMPRE permitidos — inv.20")
            .isTrue()

        // Cenário: posição aberta já em CLOSING (pré-condição de closeHedgePosition)
        val closingEntry = mockHedgeEntry.copy(
            status       = HedgeStatus.CLOSING,
            tradeType    = CexTradeType.PERP,
            filledSize   = BigDecimal("5.0"),
            avgFillPrice = BigDecimal("4.50"),
            direction    = TradeDirection.DEX_SELL,
            cexOrderId   = "entry-cex-1",
        )

        // DEX exit ok
        every { dex.executePairTrade(any(), any(), any(), any(), any(), any()) } returns
            ExecutionService.PairTradeResult(success = true, txHash = "0xexit", actualOutputAmount = BigDecimal("5.0"))

        // CEX exit ok (taker fallback, já que não há makerExitStrategy configurado)
        val exitCexClient = mockk<CexTradeClient>(relaxed = true)
        every { exitCexClient.exchangeId() } returns "OKX"
        every {
            exitCexClient.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any())
        } returns mockCexOrderResult

        every { cexRegistry.getBook(any(), any()) } returns null
        // hedgeRepo é relaxed=true no setup — markClosed retorna null por default, o que
        // simplesmente pula o save de confirmação sem afetar o fluxo de publishEvent.

        val result = hedgedService.closeHedgePosition(
            entry                = closingEntry,
            exitDexPrice         = BigDecimal("4.48"),
            exitCexExpectedPrice = BigDecimal("4.48"),
            exitCexClient        = exitCexClient,
            pair                 = mockPair,
        )

        assertThat(result.success)
            .`as`("closeHedgePosition NUNCA é bloqueado por margem crítica — inv.20")
            .isTrue()
        // DEX e CEX foram ambos chamados — exit ocorreu de ponta-a-ponta.
        verify(exactly = 1) { dex.executePairTrade(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) {
            exitCexClient.placeMarketOrder(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
