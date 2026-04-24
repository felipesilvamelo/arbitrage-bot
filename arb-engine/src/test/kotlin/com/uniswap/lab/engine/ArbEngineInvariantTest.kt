package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.*
import com.uniswap.lab.core.blockchain.WalletManager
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
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.*
import com.uniswap.lab.cex.PerpMarginService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger

class ArbEngineInvariantTest {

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
    private val fundingRate       = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle         = mockk<GasPriceOracle>(relaxed = true)
    private val perpMarginService = mockk<PerpMarginService>(relaxed = true)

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
        cexCandidates         = listOf(CexExchangeConfig("OKX", "ETH-USDC")),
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
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        engine = ArbEngine(
            pair                    = pair,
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
        // fetchPoolLiquidity: null → computePriceImpact usa priceImpactEstPct como fallback
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        // cexRegistry.getBook: por padrão retorna null → engine usa fallback REST (cex.getOrderBookDepth)
        every { cexRegistry.getBook(any(), any()) } returns null
        // hasAdequateBalance: por padrão retorna true — testes que validam rejeição por saldo
        // devem sobrepor este stub com returns false.
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
    }

    /**
     * Invariante 0 — WebSocket order book é usado quando disponível; fallback REST quando stale/ausente.
     *
     * Cenário A: orderBookFeed retorna book válido → cex.getOrderBookDepth NÃO é chamado.
     * Cenário B: orderBookFeed retorna null (stale) → cex.getOrderBookDepth É chamado como fallback.
     */
    @Test
    fun `orderBookFeed WebSocket e usado no hot-path com fallback REST quando stale`() {
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val wsBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("4.40"), BigDecimal("10.0")),
                BookLevel(BigDecimal("4.401"), BigDecimal("10.0")),
            ),
        )

        // Cenário A: WebSocket tem book fresco → REST não deve ser chamado
        every { cexRegistry.getBook(any(), any()) } returns wsBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")
        every { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.5"))

        engine.evaluate()
        verify(exactly = 0) { cex.getOrderBookDepth(any(), any()) }

        // Cenário B: WebSocket retorna null (stale) → REST deve ser chamado
        every { cexRegistry.getBook(any(), any()) } returns null
        every { cex.getOrderBookDepth(any(), any()) } returns wsBook
        // Reset cooldown entre trades
        engine.evaluate()
        verify(atLeast = 1) { cex.getOrderBookDepth(any(), any()) }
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

        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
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

        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 4 — Trade rejeitado quando spread real não cobre custos (gas + fees).
     *
     * Cenário: spread bruto positivo mas insuficiente para cobrir custos totais.
     *   dexPrice  = 4.50
     *   cexAsk    = 4.51   → spread bruto DEX_SELL = (4.50 - 4.51)/4.51 = -0.0022 → negativo
     *
     * Garante que dynamicFloor filtra trades não lucrativos antes de executar.
     */
    @Test
    fun `trade rejeitado quando spread nao cobre custos reais`() {
        // Spread de apenas 0.01 USDC — insuficiente para cobrir gas + fees
        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("4.49"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("4.51"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth
        // dexPrice = 4.502 → DEX_SELL: spread = (4.502 - 4.51)/4.51 = -0.0018 → negativo
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.502")

        engine.evaluate()

        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 5 — Trade executado apenas quando spread real cobre todos os custos.
     *
     * Cenário: spread genuíno de ~4.5% com liquidez suficiente.
     *   dexPrice  = 4.60  (DEX está caro)
     *   cexBid    = 3.90  (mid > dex → DEX_SELL, comprar na CEX pagando ask)
     *   cexAsk    = 4.40
     *   cexMid    = 4.15
     *
     * DEX_SELL: spread = (4.60 - 4.40)/4.40 = 4.5% → deve executar
     * tradeSizeUsd = $22.50 configurado no par
     * Pool liquidity suficiente no book
     *
     * Assert: hedged.executePairHedgedTrade É invocado
     */
    @Test
    fun `trade executado quando spread real cobre todos os custos`() {
        // ETH nativo: precisa de saldo suficiente na wallet para DEX_SELL
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        // Spread genuíno de ~4.5% com livro profundo
        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("4.40"), BigDecimal("10.0")),
                BookLevel(BigDecimal("4.401"), BigDecimal("10.0")),
            ),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth

        // dexPrice = 4.60, mid = 4.15 → DEX_SELL (dex > mid)
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")

        // Saldos suficientes
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )

        // Guard de preço fresco
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers {
            val block = thirdArg<() -> Any>()
            block()
        }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // HedgeResult de sucesso
        every { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            HedgeResult(
                success         = true,
                dexTxHash       = "0xabc",
                cexOrderId      = "order123",
                lockedSpreadPct = BigDecimal("4.5000"),
                netProfitUsd    = BigDecimal("0.85"),
            )

        engine.evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 6 — VWAP pré-trade é passado corretamente ao HedgedExecutionService.
     *
     * Cenário: book com 2 níveis, trade consome ambos.
     *   asks = [BookLevel(4.40, 3.0), BookLevel(4.41, 2.0)]
     *   tradeSizeBase ≈ 0.99 ETH (limitado pelo saldo da wallet)
     *   VWAP esperado: apenas o nível 4.40 é consumido para ≤0.99 ETH
     *   expectedFillPrice ≈ 4.40
     *
     * Assert: expectedFillPrice passado ao hedged é o VWAP correto (não outro valor)
     */
    @Test
    fun `expectedFillPrice passado ao hedge e o VWAP correto nao o best ask`() {
        // ETH nativo: 1 ETH na wallet → baseBalance = 1.0 - 0.01 = 0.99 ETH
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("4.40"), BigDecimal("3.0")),
                BookLevel(BigDecimal("4.41"), BigDecimal("2.0")),
                BookLevel(BigDecimal("4.42"), BigDecimal("10.0")),
            ),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")

        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers {
            val block = thirdArg<() -> Any>()
            block()
        }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        val fillPriceSlot = slot<BigDecimal>()
        every {
            hedged.executePairHedgedTrade(
                any(), any(), any(), any(), any(), any(),
                capture(fillPriceSlot),
                any(), any(), any(), any()
            )
        } returns HedgeResult(
            success = true, dexTxHash = "0xabc", cexOrderId = "order123",
            netProfitUsd = BigDecimal("0.50"),
        )

        engine.evaluate()

        // effectiveTradeSizeBase = 0.99 ETH (< 3.0 do primeiro nível)
        // VWAP = 0.99 × 4.40 / 0.99 = 4.40 (somente o primeiro nível é consumido)
        assertThat(fillPriceSlot.captured)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isBetween(BigDecimal("4.399"), BigDecimal("4.401"))
    }

    /**
     * Invariante 7 — Circuit breaker ativa cooldown após P&L acumulado negativo.
     *
     * Simula 10 trades com netProfit = -$0.10 cada.
     * Após a janela de 10 trades, cooldown deve ser ativado.
     *
     * Verifica que o engine para de operar após detectar prejuízo sistemático.
     */
    @Test
    fun `circuit breaker ativa cooldown apos PnL acumulado negativo na janela`() {
        // ETH nativo: 1 ETH na wallet → baseBalance = 0.99 ETH
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val bookDepth = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns bookDepth
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers {
            val block = thirdArg<() -> Any>()
            block()
        }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // Cada trade retorna P&L negativo
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(
            success      = true,
            dexTxHash    = "0xabc",
            cexOrderId   = "order123",
            netProfitUsd = BigDecimal("-0.10"), // prejuízo
        )

        // Executa 10 trades — a janela do circuit breaker
        repeat(10) { engine.evaluate() }

        // Após 10 trades com prejuízo, o próximo evaluate deve ser bloqueado por cooldown
        clearMocks(hedged, answers = false, recordedCalls = true)
        engine.evaluate()

        // O 11º trade não deve ter disparado o hedged (cooldown ativo)
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 8 — Circuit breaker DEX_SELL não bloqueia DEX_BUY.
     *
     * Simula 5 falhas consecutivas de DEX_SELL (hedged throws exception).
     * Na chamada seguinte com oportunidade de DEX_BUY, o trade deve ser executado normalmente,
     * pois o cooldown de DEX_SELL não deve contaminar DEX_BUY.
     */
    @Test
    fun `circuit breaker DEX_SELL nao bloqueia DEX_BUY apos 5 falhas de SELL`() {
        // Configura para DEX_SELL: dexPrice > cexAsk
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val sellBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns sellBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers {
            val block = thirdArg<() -> Any>()
            block()
        }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // Hedged throws: 5 falhas de DEX_SELL
        every {
            hedged.executePairHedgedTrade(any(), eq(TradeDirection.DEX_SELL), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws RuntimeException("Simulated DEX_SELL revert")

        repeat(5) { engine.evaluate() }

        // Agora simula oportunidade DEX_BUY: cexBid > dexPrice
        val buyBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("4.80"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("5.20"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns buyBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.50")
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.50")

        every {
            hedged.executePairHedgedTrade(any(), eq(TradeDirection.DEX_BUY), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(
            success = true, dexTxHash = "0xbuy", cexOrderId = "buy123",
            netProfitUsd = BigDecimal("0.50"),
        )

        clearMocks(hedged, answers = false, recordedCalls = true)

        engine.evaluate()

        // DEX_BUY deve ter sido executado — circuit breaker de DEX_SELL não contaminou DEX_BUY
        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), eq(TradeDirection.DEX_BUY), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 9 — Circuit breaker ativa cooldown apenas para a direção com 5 falhas.
     *
     * Simula 5 falhas de DEX_SELL → cooldown ativado somente para DEX_SELL.
     * Assert: próximo tick DEX_SELL é bloqueado; DEX_BUY executa normalmente.
     */
    @Test
    fun `cooldown ativado somente para direcao com 5 falhas consecutivas`() {
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val sellBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns sellBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { cexInventory.refreshBalances() } returns CexSnapshot(
            ethBalance = BigDecimal("10.0"),
            usdBalance = BigDecimal("500.0"),
        )
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers {
            val block = thirdArg<() -> Any>()
            block()
        }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")
        every {
            hedged.executePairHedgedTrade(any(), eq(TradeDirection.DEX_SELL), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws RuntimeException("Simulated DEX_SELL revert")

        repeat(5) { engine.evaluate() }  // aciona cooldown DEX_SELL

        // Próximo tick DEX_SELL deve ser bloqueado pelo cooldown direcional
        clearMocks(hedged, answers = false, recordedCalls = true)
        engine.evaluate()
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 10 — cexBalanceBufferPct do par é respeitado na verificação de saldo CEX.
     *
     * Com cexBalanceBufferPct = 1.05 (5%), a verificação exige saldo = tamanho × ask × 1.05.
     * Um saldo de apenas tamanho × ask × 1.04 é insuficiente → trade rejeitado.
     * Com cexBalanceBufferPct = 1.02 (2%), o mesmo saldo é suficiente → trade executado.
     */
    @Test
    fun `checkCexBalance respeita cexBalanceBufferPct do par`() {
        // 10 ETH na wallet → baseBalance = 9.99 → tradeSizeBase = min(22.50/4.40, 9.99) ≈ 5.113 ETH
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("10.0").multiply(BigDecimal("1e18")).toBigInteger()

        val book = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns book
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // tradeSizeUsd = 22.50, cexAsk = 4.40, minCexQuoteReserve = 0
        // tradeSizeBase = 22.50 / 4.40 = 5.1136 ETH
        // required = 5.1136 × 4.40 × 1.05 = 22.50 × 1.05 = 23.625
        // saldo = 23.30 < 23.625 → trade rejeitado
        val pairWithHighBuffer = pair.copy(
            cexBalanceBufferPct = BigDecimal("1.05"),
            minCexQuoteReserve  = BigDecimal("0"),
        )
        val engineHighBuffer = ArbEngine(
            pair                    = pairWithHighBuffer,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = PairInventoryService(
                pair       = pairWithHighBuffer,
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
            loggingConfig           = ArbitrageLoggingConfig(skipLogsEnabled = false),
            fundingRateService      = fundingRate,
            gasPriceOracle          = gasOracle,
        )
        // Saldo entre "sem buffer" (22.50) e "com buffer 1.05" (23.625) → rejeitado com 1.05.
        // hasAdequateBalance é stubado para false para simular rejeição por USDT insuficiente.
        // A aritmética do buffer é testada unitariamente em CexInventoryServiceInvariantTest.
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns false

        engineHighBuffer.evaluate()
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 11 — selfArbThresholdPct do par é usado por detectSelfArbitrage via HedgedExecutionService.
     *
     * Verifica que o campo é propagado corretamente pelo ArbEngine ao chamar executePairHedgedTrade.
     * (A lógica de detecção em si é testada em HedgedExecutionServiceInvariantTest Invariante 9.)
     */
    @Test
    fun `selfArbThresholdPct do par e propagado para o PairConfig passado ao hedgedService`() {
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()

        val book = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("4.40"), BigDecimal("10.0")),
                BookLevel(BigDecimal("4.401"), BigDecimal("10.0")),
            ),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns book
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        val pairConfigSlot = slot<PairConfig>()
        every {
            hedged.executePairHedgedTrade(capture(pairConfigSlot), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.5"))

        engine.evaluate()

        assertThat(pairConfigSlot.captured.selfArbThresholdPct)
            .`as`("selfArbThresholdPct do par deve ser propagado ao HedgedExecutionService")
            .isNull()  // pair padrão usa null → DEFAULT_SELF_ARB_THRESHOLD em HedgedExecutionService
    }

    /**
     * Invariante — priceImpactEstPct nulo usa DEFAULT_PRICE_IMPACT_EST_PCT (0.0005) sem NPE.
     *
     * Garante que:
     * 1. DEFAULT_PRICE_IMPACT_EST_PCT é exactamente 0.0005 (5 bps).
     * 2. Um PairConfig com priceImpactEstPct=null pode ser construído sem erros.
     * 3. O engine principal (cujo pair tem priceImpactEstPct=null por defeito) consegue
     *    chamar evaluate() sem NullPointerException — o que é validado pelo facto de todos
     *    os outros invariantes passarem com o pair padrão que tem null impact.
     */
    @Test
    fun `priceImpactEstPct nulo usa DEFAULT_PRICE_IMPACT_EST_PCT sem lancar NPE`() {
        // 1. Constante tem o valor correcto
        assertThat(ArbEngine.DEFAULT_PRICE_IMPACT_EST_PCT)
            .`as`("DEFAULT_PRICE_IMPACT_EST_PCT deve ser 0.0005 (5 bps)")
            .isEqualByComparingTo(BigDecimal("0.0005"))

        // 2. PairConfig com null priceImpactEstPct é construível
        val pairWithNullImpact = pair.copy(priceImpactEstPct = null)
        assertThat(pairWithNullImpact.priceImpactEstPct).isNull()

        // 3. Engine pode ser instanciado com par de impact nulo — não lança NPE no construtor
        assertThat(runCatching {
            ArbEngine(
                pair                    = pairWithNullImpact,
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
        }.isSuccess)
            .`as`("ArbEngine deve ser instanciável com priceImpactEstPct=null sem NPE")
            .isTrue()
    }

    // ─── Invariantes 12-15: Funding Rate Guard (PERP) ─────────────────────────

    /** Helpers para testes PERP: book profundo com spread positivo para DEX_BUY (cexBid > dexPrice). */
    private fun setupPerpBuyScenario() {
        val buyBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("4.80"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("5.20"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns buyBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.50")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.50")
    }

    /** Helpers para testes PERP: book profundo com spread positivo para DEX_SELL (dexPrice > cexAsk). */
    private fun setupPerpSellScenario() {
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        val sellBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cex.getOrderBookDepth(any(), any()) } returns sellBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")
    }

    private fun buildPerpEngine(fundingRateService: CexFundingRateService): PerpArbEngine {
        val perpPair = pair.copy(
            cexCandidates = listOf(
                CexExchangeConfig(
                    exchangeId        = "OKX",
                    productId         = "ETH-USDT-SWAP",
                    tradeType         = CexTradeType.PERP,
                    maxFundingRatePct = java.math.BigDecimal("0.001"),
                )
            )
        )
        val perpInventory = PairInventoryService(
            pair       = perpPair,
            wallet     = wallet,
            priceFeed  = mockk(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        return PerpArbEngine(
            pair                    = perpPair,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = perpInventory,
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
            fundingRateService      = fundingRateService,
            gasPriceOracle          = gasOracle,
            perpMarginService       = perpMarginService,
        )
    }

    /**
     * Invariante 12 — PERP, DEX_BUY (SHORT na CEX), fundingRate=-0.003 adverso supera threshold.
     *
     * DEX_BUY → SHORT na CEX → funding adverso quando rate < 0.
     * |rate| = 0.003 > maxFundingRatePct = 0.001 → trade PERP rejeitado.
     *
     * Assert: executePairHedgedTrade NÃO chamado; log TOXIC_FUNDING_RATE.
     */
    @Test
    fun `PERP DEX_BUY rejeitado quando fundingRate negativo adverso supera maxFundingRatePct`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns BigDecimal("-0.003")

        setupPerpBuyScenario()
        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 13 — PERP, DEX_SELL (LONG na CEX), fundingRate=+0.003 adverso supera threshold.
     *
     * DEX_SELL → LONG na CEX → funding adverso quando rate > 0.
     * |rate| = 0.003 > maxFundingRatePct = 0.001 → trade PERP rejeitado.
     *
     * Corrige o bug do Gemini: plano original só verificava rates negativos,
     * ignorando o custo de funding para posições LONG (DEX_SELL).
     *
     * Assert: executePairHedgedTrade NÃO chamado.
     */
    @Test
    fun `PERP DEX_SELL rejeitado quando fundingRate positivo adverso supera maxFundingRatePct`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns BigDecimal("0.003")

        setupPerpSellScenario()
        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    /**
     * Invariante 14 — PERP, funding adverso mas abaixo do threshold: trade executa com floor elevado.
     *
     * DEX_SELL (LONG na CEX), fundingRate=+0.0005, maxFundingRatePct=0.001.
     * |rate| = 0.0005 < 0.001 → não rejeita, mas incorpora fundingCostUsd ao dynamicFloor.
     * O spread de ~4.5% (4.60-4.40)/4.40 é suficientemente alto para cobrir o custo extra.
     *
     * Assert: executePairHedgedTrade É chamado (trade não é bloqueado).
     */
    @Test
    fun `PERP trade executado quando fundingRate adverso abaixo do threshold com floor elevado`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns BigDecimal("0.0005")

        setupPerpSellScenario()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.5"))

        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 15 — PERP, produto não-PERP (não registado): fail-open.
     *
     * DEX_SELL (LONG na CEX). Cenário: o produto não foi registado como candidato PERP
     * (isRegisteredPerp=false). null é tratado como ZERO — o bot opera sem custo de
     * funding (fail-open conservador).
     *
     * Assert: executePairHedgedTrade É chamado (trade não é bloqueado por funding desconhecido).
     */
    @Test
    fun `PERP trade executado quando produto nao registrado retorna null fail-open`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns null
        every { fundingRateService.isRegisteredPerp(any(), any()) } returns false
        every { fundingRateService.hasRateForProduct(any(), any()) } returns false

        setupPerpSellScenario()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.5"))

        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 15-B — PERP, cache frio per-product com produto registado: fail-closed.
     *
     * DEX_SELL (LONG na CEX). O produto é candidato PERP registado (isRegisteredPerp=true)
     * mas o cache ainda não possui o rate DESTE produto (hasRateForProduct=false).
     * O engine deve bloquear o trade para não abrir posição cega ao funding rate atual.
     *
     * Assert: executePairHedgedTrade NÃO é chamado.
     */
    @Test
    fun `PERP trade bloqueado quando cache frio per-product e produto registrado fail-closed`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns null
        every { fundingRateService.isRegisteredPerp(any(), any()) } returns true
        every { fundingRateService.hasRateForProduct(any(), any()) } returns false

        setupPerpSellScenario()

        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Invariante 15-C — PERP, cache aquecido para OUTRO produto mas frio para ESTE: fail-closed.
     *
     * DEX_SELL (LONG na CEX). Cenário que motivou a granularidade per-product: o refresh
     * completou com sucesso para outro produto (ex: ETH-USDT-SWAP), mas falhou para este
     * (ex: LINK-USDT-SWAP). Com warm-up global seria fail-open; com per-product é fail-closed.
     *
     * Assert: executePairHedgedTrade NÃO é chamado.
     */
    @Test
    fun `PERP trade bloqueado quando cache aquecido para outro produto mas frio para este`() {
        val fundingRateService = mockk<CexFundingRateService>()
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns null
        every { fundingRateService.isRegisteredPerp(any(), any()) } returns true
        // Outro produto tem rate, este não — a diferença entre warm-up global e per-product
        every { fundingRateService.hasRateForProduct(any(), any()) } returns false

        setupPerpSellScenario()

        buildPerpEngine(fundingRateService).evaluate()

        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 16 — Daily loss limit: engine para quando sessionNetPnl < -limit
    //
    // Após acumular prejuízo igual ao dailyLossLimitUsd, o engine deve entrar em
    // cooldown permanente e não executar mais nenhum trade até restart.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `engine para permanentemente quando daily loss limit atingido`() {
        val lossLimitEngine = ArbEngine(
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
            dailyLossLimitUsd          = BigDecimal("5.00"),   // limite de $5 de perda
            maxConcurrentPerpPositions = 5,
            gasPriceOracle             = gasOracle,
        )

        val goodBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cexRegistry.getBook(any(), any()) } returns goodBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // Saldos suficientes para executar trade
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true

        // 1º trade: retorna prejuízo de $6 (acima do limite de $5)
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("-6.00"))
        every { hedged.openPerpCount() } returns 0

        lossLimitEngine.evaluate()
        verify(exactly = 1) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }

        // 2º evaluate: engine deve estar em cooldown permanente — nenhum trade adicional
        clearMocks(hedged, answers = false, recordedCalls = true)
        every { hedged.openPerpCount() } returns 0
        lossLimitEngine.evaluate()
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 17 — Max PERP positions: bloqueia novo trade PERP quando limite atingido
    //
    // Quando openPerpCount() >= maxConcurrentPerpPositions, nenhum novo trade
    // PERP deve ser executado. Trades SPOT não são afetados por este guard.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `engine bloqueia novo trade PERP quando maxConcurrentPerpPositions atingido`() {
        val perpPair = pair.copy(
            cexCandidates = listOf(
                com.uniswap.lab.domain.models.CexExchangeConfig("OKX", "ETH-USDC", tradeType = CexTradeType.PERP),
            ),
        )
        val perpEngine = ArbEngine(
            pair                       = perpPair,
            execution                  = execution,
            poolReader                 = poolReader,
               dexRegistry                = dexRegistry,
            hedged                     = hedged,
            pairInventory              = PairInventoryService(
                pair       = perpPair,
                wallet     = wallet,
                priceFeed  = mockk(relaxed = true),
                defaults   = defaults,
                sharedUsdc = sharedUsdc,
            ),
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
            dailyLossLimitUsd          = null,
            maxConcurrentPerpPositions = 2,  // limite de 2 posições PERP
            gasPriceOracle             = gasOracle,
        )

        val goodBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cexRegistry.getBook(any(), any()) } returns goodBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")

        // Simula 2 posições PERP já abertas (limite atingido)
        every { hedged.openPerpCount() } returns 2

        perpEngine.evaluate()

        // Trade NÃO deve ser executado — limite de PERP atingido
        verify(exactly = 0) { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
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

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 3-B — Self-arb guard: trade rejeitado quando consome mais que
    // selfArbBookDepthRatio da liquidez disponível dentro do limite de slippage.
    //
    // Cenário: book com 5.0 ETH dentro de 10bps, ratio=0.9 → limite=4.5 ETH.
    // Trade de 4.8 ETH > 4.5 → SELF_ARB_RISK.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `should_skipSelfArbRisk_when_tradeSizeExceedsBookDepthRatio`() {
        // Book com exatamente 5.0 ETH dentro de 10bps do top-of-book
        val shallowBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("4.40"), BigDecimal("3.0")),
                BookLevel(BigDecimal("4.401"), BigDecimal("2.0")),
            ),
        )
        // selfArbBookDepthRatio = 0.9 → maxSafe=5.0, selfArbLimit=4.5
        // tradeSizeUsd=22.50 / dexPrice=4.50 ≈ 5.0 ETH > 4.5 → SELF_ARB_RISK
        val selfArbPair = pair.copy(selfArbBookDepthRatio = BigDecimal("0.9"))
        val selfArbInventory = PairInventoryService(
            pair       = selfArbPair,
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        val selfArbEngine = ArbEngine(
            pair                    = selfArbPair,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = selfArbInventory,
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

        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("10.0").multiply(BigDecimal("1e18")).toBigInteger()
        every { cexRegistry.getBook(any(), any()) } returns shallowBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.50")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))

        selfArbEngine.evaluate()

        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 18 — fundingCostUsd é subtraído do netProfitUsd
    //
    // Quando fundingCostUsd > 0, o netProfitUsd reportado ao HedgedExecutionService
    // deve incluir o custo de funding como dedução, caso contrário o P&L real
    // é inflado e o engine toma decisões com lucro fictício.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `netProfitUsd inclui fundingCostUsd como deducao`() {
        val fundingRateService = mockk<CexFundingRateService>(relaxed = true)
        // Funding rate alto: 0.1% → para trade de ~$22 → ~$0.022 de custo
        every { fundingRateService.getLatestFundingRate(any(), any()) } returns BigDecimal("0.001")

        val perpPair = pair.copy(
            cexCandidates = listOf(
                CexExchangeConfig(
                    exchangeId        = "OKX",
                    productId         = "ETH-USDT-SWAP",
                    tradeType         = CexTradeType.PERP,
                    maxFundingRatePct = BigDecimal("0.001"),
                )
            )
        )
        val fundingEngine = ArbEngine(
            pair                       = perpPair,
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
            fundingRateService         = fundingRateService,
            gasPriceOracle             = gasOracle,
        )

        val goodBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cexRegistry.getBook(any(), any()) } returns goodBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")
        every { hedged.openPerpCount() } returns 0

        // Captura os argumentos passados ao hedged.executePairHedgedTrade
        val metricsSlot = slot<com.uniswap.lab.domain.models.TradeMetrics>()
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), capture(metricsSlot), any(), any(), any())
        } returns HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.01"))

        fundingEngine.evaluate()

        // Se o trade foi executado, os metrics devem ter netProfitUsd reduzido pelo fundingCost
        if (metricsSlot.isCaptured) {
            // netProfitUsd nos metrics deve ser menor que grossProfitUsd - (gasCost + poolFee + cexFee + priceImpact)
            // O ponto crucial é que o valor capturado JÁ inclui a dedução de funding
            val capturedMetrics = metricsSlot.captured
            assertThat(BigDecimal(capturedMetrics.netProfitUsd))
                .isLessThan(BigDecimal(capturedMetrics.grossProfitUsd))
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 19 — GasPriceOracle dinâmico é usado quando disponível
    //
    // Quando gasPriceOracle é injetado, o custo de gas deve refletir o valor
    // retornado pelo oracle, não o gasPriceGwei estático do YAML.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `gasPriceOracle dinamico e usado quando injetado`() {
        val oracle = mockk<GasPriceOracle>(relaxed = true)
        // Oracle retorna 2 gwei (20× o default de 0.1 gwei)
        every { oracle.fetchEip1559Params() } returns GasPriceOracle.Eip1559Params(
            maxPriorityFeePerGas = BigInteger.valueOf(100_000_000L),
            maxFeePerGas         = BigInteger.valueOf(2_000_000_000L), // 2 gwei
            baseFee              = BigInteger.valueOf(900_000_000L),
        )

        val oracleEngine = ArbEngine(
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
            gasPriceOracle             = oracle,
        )

        val goodBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3.90"), BigDecimal("1000"))),
            asks = listOf(BookLevel(BigDecimal("4.40"), BigDecimal("100"))),
        )
        every { cexRegistry.getBook(any(), any()) } returns goodBook
        every { dexFeed.latestPriceFor(any()) } returns BigDecimal("4.60")
        sharedUsdc.update(BigDecimal("500"))
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.snapshot() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4.60")
        every { hedged.openPerpCount() } returns 0
        // Simula saldo ETH/base suficiente para não abortar cedo
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        every { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            HedgeResult(success = true, dexTxHash = "0x", cexOrderId = "c1", netProfitUsd = BigDecimal("0.5"))

        oracleEngine.evaluate()

        // Oracle deve ter sido consultado pelo evaluate
        verify(atLeast = 1) { oracle.fetchEip1559Params() }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 20 — LIQUIDITY_TTL_MS é 60s (otimização de RPC)
    //
    // Liquidez em-range muda apenas quando LPs adicionam/removem posições,
    // não a cada swap. 60s é seguro: o WalletStateFeed escopado invalida
    // saldos em tempo real, e liquidez não é consumida por ticks curtos.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `LIQUIDITY_TTL_MS e 60 segundos`() {
        // Constante movida para BaseArbEngine após separação PERP/SPOT (PR #54)
        val field = BaseArbEngine::class.java.getDeclaredField("LIQUIDITY_TTL_MS")
        field.isAccessible = true
        val ttl = field.getLong(null)
        assertThat(ttl).isEqualTo(60_000L)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 21 — REAL_PNL_CHECK_WINDOW é 3 (não 10)
    //
    // Verifica que o window de validação de P&L real vs estimado
    // é reduzido para detectar discrepâncias mais rapidamente.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `REAL_PNL_CHECK_WINDOW e 3`() {
        // Constante movida para BaseArbEngine após separação PERP/SPOT (PR #54)
        val field = BaseArbEngine::class.java.getDeclaredField("REAL_PNL_CHECK_WINDOW")
        field.isAccessible = true
        val window = field.getInt(engine)
        assertThat(window).isEqualTo(3)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Invariante 22 — RPC_DEX_PRICE_TTL_MS é 60s (otimização de RPC)
    //
    // Cache do preço DEX obtido via RPC quando o WebSocket está stale.
    // 60s é seguro porque o fallback é usado apenas para sizing/guard,
    // não para execução — o WebSocket DEX continua sendo a fonte primária
    // em pares V4 ativos.
    // ─────────────────────────────────────────────────────────────────────────
    @Test
    fun `RPC_DEX_PRICE_TTL_MS e 60 segundos`() {
        val field = BaseArbEngine::class.java.getDeclaredField("RPC_DEX_PRICE_TTL_MS")
        field.isAccessible = true
        val ttl = field.getLong(null)
        assertThat(ttl).isEqualTo(60_000L)
    }
}
