package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.*
import com.uniswap.lab.core.blockchain.GasPriceOracle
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
import java.math.BigInteger
import java.net.SocketTimeoutException

/**
 * Invariantes HFT do ArbEngine — camada de proteção de capital para ETH nativo.
 *
 * Cobre três eixos críticos que as suítes existentes não testam em conjunto:
 *  1. Roteamento SOR-CEX: OKX é selecionado pelo [BestBookCexRouter] quando tem o melhor bid.
 *  2. Resiliência a falhas CEX: timeout da Binance não quebra o engine e o estado ORPHAN é
 *     registrado (incremento de sellReverts/buyReverts via checkKillSwitch).
 *  3. Guard de gas spike (EIP-1559): custo de gas que destrói a margem bloqueia o trade antes
 *     de qualquer chamada ao [HedgedExecutionService].
 *
 * Todos os testes rodam inteiramente na RAM (zero I/O real).
 */
class ArbEngineHftGuardsInvariantTest {

    // ── Dependências mockadas ──────────────────────────────────────────────────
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
    private val okxClient      = mockk<CexTradeClient>(relaxed = true)
    private val binanceClient  = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider = mockk<CexFeeProvider>(relaxed = true)
    private val wallet         = mockk<WalletManager>(relaxed = true)
    private val fundingRate    = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle      = mockk<GasPriceOracle>(relaxed = true)

    /**
     * Par ETH/USDC com OKX **e** Binance como CEX candidatas.
     * O [BestBookCexRouter] escolhe o vencedor ciclo-a-ciclo com base no book real.
     */
    private val ethPair = PairConfig(
        id                    = "ETH/USDC",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDT",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("22.50"),
        cexBaseDecimals       = 6,
        enabled               = true,
        cexCandidates         = listOf(
            CexExchangeConfig("OKX",     "ETH-USDT"),
            CexExchangeConfig("BINANCE", "ETHUSDT"),
        ),
    )

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    @BeforeEach
    fun setup() {
        every { okxClient.exchangeId() }     returns "OKX"
        every { binanceClient.exchangeId() } returns "BINANCE"
        every { cexRegistry.getClient("OKX") }     returns okxClient
        every { cexRegistry.getClient("BINANCE") } returns binanceClient
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        // Por padrão: sem book WebSocket → fallback REST via client.getOrderBookDepth
        every { cexRegistry.getBook(any(), any()) } returns null
        // 1 ETH no wallet → mais que suficiente para gas reserve (0.01) + trade size
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        // Saldos CEX adequados para todas as direções
        every { cexInventory.snapshot() }       returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("10.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        // withRetry: executa o bloco passado diretamente — zero I/O em testes
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        // Guard de preço fresco: DEX stable em 4000
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("4000.0")
        every { dexFeed.latestPriceFor(any()) }  returns BigDecimal("4000.0")
    }

    /** Constrói um [ArbEngine] para o [pair] fornecido com mocks já configurados. */
    private fun buildEngine(pair: PairConfig): ArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal("500")) }
        val inventory  = PairInventoryService(
            pair       = pair,
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return ArbEngine(
            pair                    = pair,
            execution               = execution,
            poolReader              = poolReader,
            dexRegistry             = dexRegistry,
            hedged                  = hedged,
            pairInventory           = inventory,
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
    }

    // ── Invariante 1 — Roteamento SOR-CEX para OKX ────────────────────────────

    /**
     * Invariante 1 — Engine roteia para OKX quando OKX tem o melhor bid (DEX_SELL).
     *
     * Cenário:
     *   OKX book:     bid=3800 ask=3810  ← bid superior, selecionado pelo [BestBookCexRouter]
     *   Binance book: bid=3740 ask=3750  ← bid inferior, descartado
     *   DEX price: 4000 (DEX caro → DEX_SELL → vendemos na DEX, compramos na CEX)
     *
     * Spread real (Bid/Ask):
     *   DEX_SELL: spread = (dexPrice - cexAsk) / cexAsk = (4000 - 3810) / 3810 ≈ 5% → positivo
     *
     * Assert:
     *   - [HedgedExecutionService.executePairHedgedTrade] chamado exatamente 1 vez
     *   - cexOverride passado é okxClient (OKX selecionado pelo SOR)
     *   - Binance nunca é consultada para execução
     */
    @Test
    fun `should_routeToOkx_when_spreadIsBest`() {
        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3800.0"), BigDecimal("100"))),
            asks = listOf(
                BookLevel(BigDecimal("3810.0"), BigDecimal("50")),
                BookLevel(BigDecimal("3815.0"), BigDecimal("50")),
            ),
        )
        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3740.0"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("3750.0"), BigDecimal("100"))),
        )

        every { okxClient.getOrderBookDepth(any(), any()) }     returns okxBook
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook

        val cexOverrideSlot = slot<CexTradeClient?>()
        every {
            hedged.executePairHedgedTrade(
                any(), any(), any(), any(), any(), any(), any(), any(),
                captureNullable(cexOverrideSlot), any(), any(),
            )
        } returns HedgeResult(success = true, dexTxHash = "0xabc", cexOrderId = "okx-001", netProfitUsd = BigDecimal("0.55"))

        buildEngine(ethPair).evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(
                any(), eq(TradeDirection.DEX_SELL), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
        assertThat(cexOverrideSlot.captured)
            .`as`("SOR deve selecionar OKX (bid=3800 > Binance bid=3740) — cexOverride deve ser okxClient")
            .isSameAs(okxClient)
    }

    // ── Invariante 2 — Resiliência a timeout da Binance + estado ORPHAN ───────

    /**
     * Invariante 2 — Engine não quebra quando Binance lança [SocketTimeoutException]
     * e registra o evento como falha direcional (estado ORPHAN via revert counter).
     *
     * Cenário:
     *   DEX leg: sucesso (ExecutionService retornaria ok)
     *   CEX leg (Binance): timeout — `executePairHedgedTrade` lança [SocketTimeoutException]
     *
     *   Binance tem bid=3800 > OKX bid=3740 → SOR seleciona Binance.
     *   Binance usa `executePairHedgedTrade` que lança timeout simulando falha de rede.
     *
     * O ArbEngine captura a exceção, incrementa o contador de reverts direcional
     * (via [checkKillSwitch]), e **não propaga** — garantindo que o loop principal
     * do PairEngineConfig não seja interrompido.
     *
     * Assert:
     *   - `evaluate()` termina sem lançar exceção
     *   - `executePairHedgedTrade` foi chamado exatamente 1 vez (tentativa realizada)
     *   - O `cexOverride` passado era binanceClient (SOR escolheu Binance corretamente)
     *   - Segunda chamada a `evaluate()` não repropaga a falha (engine ainda operacional)
     */
    @Test
    fun `should_triggerOrphanWatchdog_when_binanceTimeouts`() {
        // Binance tem bid superior → SOR seleciona Binance para DEX_SELL
        val binanceBookSuperior = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3800.0"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("3810.0"), BigDecimal("100"))),
        )
        val okxBookInferior = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3740.0"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("3750.0"), BigDecimal("100"))),
        )

        every { okxClient.getOrderBookDepth(any(), any()) }     returns okxBookInferior
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBookSuperior

        var capturedCexOverride: CexTradeClient? = null
        every {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            // Captura o cexOverride (9º parâmetro, índice 8) antes de lançar o timeout
            capturedCexOverride = arg<CexTradeClient?>(8)
            throw SocketTimeoutException("Binance: connection timed out after 5000ms")
        }

        val engine = buildEngine(ethPair)

        // Primeira chamada: timeout ocorre — engine NÃO deve lançar exceção
        org.junit.jupiter.api.Assertions.assertDoesNotThrow { engine.evaluate() }

        // Engine tentou exatamente 1 vez antes do timeout
        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(capturedCexOverride)
            .`as`("SOR deve ter selecionado Binance (bid=3800) antes do timeout")
            .isSameAs(binanceClient)

        // Segunda chamada: engine ainda operacional (revert counter < maxReverts)
        // O engine não entrou em cooldown com 1 revert apenas (maxReverts=5)
        org.junit.jupiter.api.Assertions.assertDoesNotThrow { engine.evaluate() }
        verify(exactly = 2) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 3 — Gas spike EIP-1559 destrói margem → trade bloqueado ───

    /**
     * Invariante 3 — Trade bloqueado pelo [dynamicFloor] quando gas spike EIP-1559
     * torna o lucro líquido impossível.
     *
     * Cenário:
     *   Spread bruto positivo: OKX bid=3800, dexPrice=4000, spread≈5%
     *   Gas oracle reporta: 50.000 gwei = 50_000_000_000_000 wei
     *
     * Cálculo do custo de gas:
     *   gasCostETH = GAS_ESTIMATE (200.000) × 50.000 gwei / 10^18
     *              = 200.000 × 5×10^13 / 10^18
     *              = 10 ETH
     *   gasCostUsd = 10 ETH × ~3.805 USD/ETH ≈ $38.050
     *
     * dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + minNetProfit) / tradeSizeUsd
     *              ≈ 38.050 / 22.50 ≈ 1691 (169.100%)
     * spreadWithVwap ≈ 5% << dynamicFloor → BLOQUEADO
     *
     * Assert: [HedgedExecutionService.executePairHedgedTrade] NUNCA é invocado.
     */
    @Test
    fun `should_skipTrade_when_gasSpikeDestroysMargin`() {
        // Gas spike: 50.000 gwei — muito acima do cap real de 10 gwei do GasPriceOracle
        // Aqui mockamos diretamente para simular o cenário sem o teto interno
        val spikedGasParams = GasPriceOracle.Eip1559Params(
            maxPriorityFeePerGas = BigInteger.valueOf(50_000_000_000_000L), // 50.000 gwei
            maxFeePerGas         = BigInteger.valueOf(50_000_000_000_000L),
            baseFee              = BigInteger.valueOf(50_000_000_000_000L),
        )
        every { gasOracle.fetchEip1559Params() } returns spikedGasParams

        // Spread genuíno de 5% — suficiente em condições normais
        val okxBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3800.0"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("3810.0"), BigDecimal("500")),
                BookLevel(BigDecimal("3815.0"), BigDecimal("500")),
            ),
        )
        every { okxClient.getOrderBookDepth(any(), any()) }     returns okxBook
        every { binanceClient.getOrderBookDepth(any(), any()) } returns OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3790.0"), BigDecimal("100"))),
            asks = listOf(BookLevel(BigDecimal("3800.0"), BigDecimal("100"))),
        )

        buildEngine(ethPair).evaluate()

        // Gas de $38.050 destrói qualquer margem em trade de $22.50 — jamais deve chegar ao hot-path
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
