package com.uniswap.lab.engine

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.cex.CexFundingRateService
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.cex.CexSnapshot
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.cex.PerpMarginService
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
import com.uniswap.lab.core.service.TradingModeToggleService
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes do Shadow Mode no [BaseArbEngine].
 *
 * Valida o invariante central do Plano de Implementação v3:
 *  - Shadow Mode **bypassa** checagens operacionais de saldo:
 *    [BaseArbEngine.checkCexBalance], [ExecutionService.checkPairTradeBalance] e
 *    [com.uniswap.lab.core.inventory.PairInventoryService.reserveUsdc].
 *    Uma oportunidade estrategicamente válida (spread > floor) deve ser registrada
 *    como shadow entry mesmo quando o capital operacional é insuficiente.
 *  - Shadow Mode **bypassa** o buffer de margem PERP:
 *    [BaseArbEngine.calculateRequiredLeverageBalance] (2× USDT) está após o bloco shadow —
 *    a simulação ocorre mesmo com USDT=0 na conta CEX.
 *  - Shadow Mode **NÃO bypassa** limites estruturais de risco:
 *    [BaseArbEngine.evaluatePositionLimits] bloqueia shadow entries quando o número máximo
 *    de posições PERP simultâneas já foi atingido.
 *
 * Eixos de cobertura (Matriz de Testes — CLAUDE.md §5):
 *  - [ArbEngine] SPOT (ETH nativo, OKX Spot)
 *  - [PerpArbEngine] PERP (contrato perpétuo, OKX)
 */
class BaseArbEngineShadowModeInvariantTest {

    // ── Dependências mockadas ─────────────────────────────────────────────────
    private val execution         = mockk<ExecutionService>(relaxed = true)
    private val poolReader     = mockk<PoolStateReader>(relaxed = true)
    private val dexRegistry   = mockk<DexAdapterRegistry>(relaxed = true)
    private val hedged            = mockk<HedgedExecutionService>(relaxed = true)
    private val cexInventory      = mockk<CexInventoryService>(relaxed = true)
    private val priceFeed         = mockk<OkxPriceFeed>(relaxed = true)
    private val dexFeed           = mockk<UniswapDexPriceFeed>(relaxed = true)
    private val cexRegistry       = mockk<CexClientRegistry>(relaxed = true)
    private val metrics           = mockk<ArbitrageMetrics>(relaxed = true)
    private val telegram          = mockk<TelegramNotifier>(relaxed = true)
    private val objectMapper      = ObjectMapper()
    private val cex               = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider    = mockk<CexFeeProvider>(relaxed = true)
    private val fundingRate       = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle         = mockk<GasPriceOracle>(relaxed = true)
    private val perpMarginService = mockk<PerpMarginService>(relaxed = true)
    private val toggleService     = mockk<TradingModeToggleService>()

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    /**
     * Par SPOT — [ArbEngine] com ETH nativo na pool OKX Spot.
     * tradeSizeUsd = $100 → trade size ≈ 0.033 ETH a $3000.
     */
    private val spotPair = PairConfig(
        id                    = "ETH/USDC",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDC",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("100"),
        cexBaseDecimals       = 6,
        enabled               = true,
        cexCandidates         = listOf(CexExchangeConfig("OKX", "ETH-USDC")),
    )

    /**
     * Par PERP — [PerpArbEngine] com contrato perpétuo OKX.
     * Mesma price ladder que o par SPOT para reutilizar o book de teste.
     */
    private val perpPair = PairConfig(
        id                    = "ETH/USDT-PERP",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDT", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDT-SWAP",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("100"),
        cexBaseDecimals       = 6,
        enabled               = true,
        cexCandidates         = listOf(
            CexExchangeConfig("OKX", "ETH-USDT-SWAP", tradeType = CexTradeType.PERP),
        ),
    )

    /**
     * Book com spread robusto para DEX_SELL:
     *   dexPrice = 3050, cexAsk = 3000 → spread ≈ 1.67% >> floor típico (~0.15%)
     * Liquidez suficiente: 5 ETH dentro de 10bps (tradeSizeBase ≈ 0.033 ETH).
     */
    private val validBookForDexSell = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("2990"), BigDecimal("10.0"))),
        asks = listOf(
            BookLevel(BigDecimal("3000"), BigDecimal("5.0")),
            BookLevel(BigDecimal("3010"), BigDecimal("5.0")),
        ),
    )

    @BeforeEach
    fun setup() {
        every { hedged.isShuttingDown() }    returns false
        every { hedged.openPerpCount() }     returns 0
        every { cex.exchangeId() }           returns "OKX"
        every { cexRegistry.getClient(any()) }  returns cex
        every { cexRegistry.getBook(any(), any()) } returns null   // força fallback REST
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexSell
        every { cexFeeProvider.getTakerFeeRate(any()) }  returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) }   returns null
        every { fundingRate.getLatestFundingRate(any(), any()) } returns BigDecimal.ZERO
        every { cexInventory.snapshot() }       returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(BigDecimal("1.0"), BigDecimal("1000"))
        every { gasOracle.fetchEip1559Params() } returns mockk(relaxed = true)
        // toggleService — shadow mode ativo por padrão nesta suíte; testes sobrepõem se necessário
        every { toggleService.isExecutionEnabled } returns false
        every { toggleService.isSpotEnabled }      returns true
        every { toggleService.isPerpEnabled }      returns true
        // freshPriceGuard: mesma price (3050) → spread ainda válido após guard
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("3050")
        every { dexFeed.latestPriceFor(any()) }   returns BigDecimal("3050")
        // withRetry: executa o bloco diretamente — zero I/O real
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        // perpMarginService: margem ok por padrão — testes que validam rejeição sobrepõem
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        // checkPairTradeBalance: ok por padrão — irrelevante em shadow (bypass), mas necessário em inv4
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Constrói [ArbEngine] SPOT com 1 ETH na wallet (gasReserve=0.01 → baseBalance=0.99 ETH)
     * e [toggleService] injetado.
     */
    private fun buildSpotEngine(): ArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal("500")) }
        val inventory  = PairInventoryService(
            pair       = spotPair,
            wallet     = mockk<WalletManager> {
                every { walletAddress }           returns "0xBot"
                every { getEthBalanceRaw(any()) } returns
                    BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
            },
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return ArbEngine(
            pair                    = spotPair,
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
            toggleService           = toggleService,
        )
    }

    /**
     * Constrói [PerpArbEngine] com 1 ETH na wallet (gas) e [toggleService] injetado.
     * [maxConcurrentPositions] controla o limite testado em Inv3.
     */
    private fun buildPerpEngine(maxConcurrentPositions: Int = 3): PerpArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal("5000")) }
        val inventory  = PairInventoryService(
            pair       = perpPair,
            wallet     = mockk<WalletManager> {
                every { walletAddress }           returns "0xBot"
                every { getEthBalanceRaw(any()) } returns
                    BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
            },
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return PerpArbEngine(
            pair                       = perpPair,
            execution                  = execution,
            poolReader                 = poolReader,
               dexRegistry                = dexRegistry,
            hedged                     = hedged,
            pairInventory              = inventory,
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
            maxConcurrentPerpPositions = maxConcurrentPositions,
            gasPriceOracle             = gasOracle,
            perpMarginService          = perpMarginService,
            toggleService              = toggleService,
        )
    }

    // ── Invariante 1 — SPOT: shadow bypassa checkCexBalance ──────────────────

    /**
     * Inv1 — Shadow Mode SPOT registra a oportunidade mesmo quando o saldo CEX é insuficiente.
     *
     * Cenário:
     *   execution_enabled = false
     *   Spread DEX_SELL ≈ 1.67% → sinal estratégico válido (acima do floor)
     *   cexInventory.hasAdequateBalance() = false → bloquearia execução real em [ArbEngine.checkCexBalance]
     *
     * Invariante: [HedgedExecutionService.recordShadowEntry] chamado 1×;
     *             [HedgedExecutionService.executePairHedgedTrade] NUNCA chamado.
     */
    @Test
    fun `should_recordShadowEntry_when_shadowModeActive_and_cexBalanceInsufficient_spot`() {
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns false
        every { toggleService.isExecutionEnabled } returns false

        buildSpotEngine().evaluate()

        verify(exactly = 1) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 2 — PERP: shadow bypassa perpMarginService ────────────────

    /**
     * Inv2 — Shadow Mode PERP registra a oportunidade mesmo quando a margem perpétua é insuficiente.
     *
     * Cenário:
     *   execution_enabled = false
     *   Spread DEX_SELL ≈ 1.67% → sinal estratégico válido
     *   perpMarginService.hasAdequatePerpMargin() = false → bloquearia execução real em
     *   [PerpArbEngine.checkCexBalance]
     *
     * Invariante: [HedgedExecutionService.recordShadowEntry] chamado 1×;
     *             [HedgedExecutionService.executePairHedgedTrade] NUNCA chamado.
     */
    @Test
    fun `should_recordShadowEntry_when_shadowModeActive_and_perpMarginInsufficient`() {
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns false
        every { toggleService.isExecutionEnabled } returns false

        buildPerpEngine().evaluate()

        verify(exactly = 1) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 3 — PERP: evaluatePositionLimits bloqueia shadow ──────────

    /**
     * Inv3 — Shadow Mode NÃO bypassa o limite de posições PERP simultâneas.
     *
     * Cenário:
     *   execution_enabled = false
     *   openPerpCount = 3 = maxConcurrentPerpPositions → [PerpArbEngine.evaluatePositionLimits]
     *   retorna skip reason antes do bloco shadow
     *
     * Invariante: [HedgedExecutionService.recordShadowEntry] NUNCA chamado.
     * Por quê: limites de posição protegem a lógica de portfólio (risco estratégico),
     * não o capital físico. Devem bloquear tanto execução real quanto shadow.
     */
    @Test
    fun `should_blockShadowEntry_when_perpPositionLimitReached`() {
        every { hedged.openPerpCount() }           returns 3   // = maxConcurrentPerpPositions
        every { toggleService.isExecutionEnabled } returns false

        buildPerpEngine(maxConcurrentPositions = 3).evaluate()

        verify(exactly = 0) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 3b — PERP: shadow bypassa calculateRequiredLeverageBalance ─

    /**
     * Inv3b — Shadow Mode bypassa o check de buffer de margem PERP (USDT=0 na conta CEX).
     *
     * Cenário reproduz exatamente o que ocorre em produção com conta OKX sem margem:
     *   execution_enabled = false
     *   cexInventory.snapshot().usdBalance = 0.00 → sem margem USDT
     *   [PerpArbEngine.calculateRequiredLeverageBalance] retornaria "PERP margin buffer insuficiente"
     *   (o SKIP[PERP_MARGIN_BUFFER] observado nos logs)
     *
     * Após o fix (mover calculateRequiredLeverageBalance para após o shadow block):
     *   Invariante: [HedgedExecutionService.recordShadowEntry] chamado 1×;
     *               o buffer de margem NÃO bloqueia a shadow entry.
     */
    @Test
    fun `should_recordShadowEntry_when_shadowModeActive_and_perpMarginBufferInsufficient`() {
        every { toggleService.isExecutionEnabled } returns false
        // Conta OKX com USDT=0 — reproduz o cenário real de produção
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("0.0"), BigDecimal("0.00"))

        buildPerpEngine().evaluate()

        verify(exactly = 1) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 5 — ERC-20 DEX_BUY: shadow bypassa checagem de USDC DEX ────

    /**
     * Par UNI/USDC para o cenário DEX_BUY: CEX bid (9.0) > DEX price (8.0).
     *
     * UNI (0x1f98...) < USDC (0x8335...) → UNI=token0 → baseIsToken0=true.
     * tradeSizeUsd=$100 → fornece o saldo fictício em shadow mode.
     */
    private val uniDexBuyPair = PairConfig(
        id                    = "UNI/USDC",
        baseToken             = TokenDescriptor("UNI", "0x1f9840a85d5aF5bf1D1762F925BDADdC4201F984", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 3000,
        poolTickSpacing       = 60,
        cexTradingProductId   = "UNI-USDT",
        cexPriceFeedProductId = "UNI-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("20"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("1.0"),
        tickIntervalMs        = 2000L,
        tradeSizeUsd          = BigDecimal("100"),
        cexBaseDecimals       = 2,
        enabled               = true,
        cexCandidates         = listOf(CexExchangeConfig("OKX", "UNI-USDT")),
    )

    /**
     * Book com spread robusto para DEX_BUY:
     *   cexBid = 9.0, dexPrice = 8.0 → direction = DEX_BUY, spread = 12.5%
     * Liquidez suficiente para o tamanho sintético de ~12.5 UNI.
     */
    private val validBookForDexBuy = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("9.0"), BigDecimal("500"))),
        asks = listOf(BookLevel(BigDecimal("9.1"), BigDecimal("500"))),
    )

    private fun buildAltEngineWithZeroUsdcBalance(): AltArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal.ZERO) }
        val inventory  = PairInventoryService(
            pair       = uniDexBuyPair,
            wallet     = mockk<WalletManager> {
                every { walletAddress }           returns "0xBot"
                every { getEthBalanceRaw(any()) } returns
                    BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
            },
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return AltArbEngine(
            pair                    = uniDexBuyPair,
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
            toggleService           = toggleService,
        )
    }

    /**
     * Inv5 — Shadow Mode ERC-20 DEX_BUY registra shadow entry mesmo com USDC=0 na carteira DEX.
     *
     * Reproduz o bug de produção onde [AltArbEngine] (UNI/USDC) bloqueava em shadow mode
     * com "DEX sem USDC suficiente" porque a verificação de saldo DEX_BUY ocorria ANTES
     * do bypass shadow (linha 387 vs. linha 529 em [BaseArbEngine]).
     *
     * Cenário:
     *   execution_enabled = false
     *   Carteira DEX: USDC = $0.00 (mín: $20.00)
     *   CEX bid (9.0) > DEX price (8.0) → direction = DEX_BUY, spread = 12.5%
     *   Shadow usa saldo fictício = pair.tradeSizeUsd = $100
     *
     * Invariante: [HedgedExecutionService.recordShadowEntry] chamado 1×;
     *             o check "DEX sem USDC suficiente" NÃO bloqueia shadow entry.
     *             A verificação real de saldo continua válida em modo execução (Inv5b).
     */
    @Test
    fun `should_recordShadowEntry_when_shadowModeActive_and_dexUsdcInsufficient_altErc20DexBuy`() {
        every { toggleService.isExecutionEnabled }  returns false
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexBuy
        every { poolReader.fetchDexPrice(any()) }  returns BigDecimal("8.0")
        every { dexFeed.latestPriceFor(any()) }    returns BigDecimal("8.0")
        // AltArbEngine busca preço ETH separadamente para o cálculo de gas
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("0.0"), BigDecimal("500.0"))

        buildAltEngineWithZeroUsdcBalance().evaluate()

        verify(exactly = 1) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Inv5b — Em execução real, a verificação de USDC DEX permanece íntegra para DEX_BUY.
     *
     * Garantia de que o fix do Inv5 não afeta o hot-path real:
     * quando execution_enabled=true e USDC=0 na DEX, o trade é bloqueado normalmente.
     *
     * Cenário:
     *   execution_enabled = true
     *   Carteira DEX: USDC = $0.00 (mín: $20.00) → deve bloquear
     *
     * Invariante: nem [recordShadowEntry] nem [executePairHedgedTrade] são chamados.
     */
    @Test
    fun `should_blockTrade_when_executionEnabled_and_dexUsdcInsufficient_altErc20DexBuy`() {
        every { toggleService.isExecutionEnabled }  returns true
        every { toggleService.isSpotEnabled }       returns true
        every { cex.getOrderBookDepth(any(), any()) } returns validBookForDexBuy
        every { poolReader.fetchDexPrice(any()) }  returns BigDecimal("8.0")
        every { dexFeed.latestPriceFor(any()) }    returns BigDecimal("8.0")
        every { priceFeed.getLatestPriceFor("ETH-USDT") } returns BigDecimal("3000")
        every { cexInventory.snapshot() } returns CexSnapshot(BigDecimal("0.0"), BigDecimal("500.0"))

        buildAltEngineWithZeroUsdcBalance().evaluate()

        verify(exactly = 0) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 6 — Guard de sanidade do preço DEX ────────────────────────

    /**
     * Inv6 — Preço DEX com ratio > 10× o preço CEX bloqueia evaluate() sem dispatch nem shadow.
     *
     * Reproduz o bug de produção AAVE/USDC onde sqrtPriceX96 próximo a 2^160 gerou
     * dexPrice ≈ 3.4×10^50 contra cexMid ≈ $3000, causando overflow em NUMERIC(18,8)
     * e DataIntegrityViolationException na gravação do hedge_journal.
     *
     * Invariante: nem [HedgedExecutionService.recordShadowEntry] nem
     * [HedgedExecutionService.executePairHedgedTrade] são chamados.
     */
    @Test
    fun `should_skipEvaluate_when_dexPriceRatioExceedsTenTimesCexMidPrice`() {
        // Simula sqrtPriceX96 próximo ao máximo (2^160): preço absurdo em produção
        val corruptedDexPrice = BigDecimal("340256786836388094070642339899681172762184831912259.7651")
        every { dexFeed.latestPriceFor(any()) }   returns corruptedDexPrice
        every { poolReader.fetchDexPrice(any()) }  returns corruptedDexPrice
        every { toggleService.isExecutionEnabled } returns false

        buildSpotEngine().evaluate()

        verify(exactly = 0) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    /**
     * Inv6b — Preço DEX com ratio < 0.1× o preço CEX (DEX 10× mais barato que CEX) também é rejeitado.
     *
     * Garante simetria do guard: sqrtPriceX96 próximo a zero produz preço minúsculo que,
     * dividido pelo decimalAdjustment, resulta em valor próximo a zero ou negativo — igualmente inválido.
     *
     * Invariante: nem [HedgedExecutionService.recordShadowEntry] nem
     * [HedgedExecutionService.executePairHedgedTrade] são chamados.
     */
    @Test
    fun `should_skipEvaluate_when_dexPriceRatioBelowOneTenthOfCexMidPrice`() {
        // CEX mid ≈ 3000, DEX = 200 → ratio = 0.0667 < 0.1 → guard ativa
        val suspiciouslyLowDexPrice = BigDecimal("200.00")
        every { dexFeed.latestPriceFor(any()) }   returns suspiciouslyLowDexPrice
        every { poolReader.fetchDexPrice(any()) }  returns suspiciouslyLowDexPrice
        every { toggleService.isExecutionEnabled } returns false

        buildSpotEngine().evaluate()

        verify(exactly = 0) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 4 — SPOT: execução real não registra shadow ───────────────

    /**
     * Inv4 — Quando execution_enabled = true o trade real é executado e shadow NÃO é registrado.
     *
     * Cenário:
     *   execution_enabled = true
     *   Saldo CEX adequado + checkPairTradeBalance ok
     *   Spread DEX_SELL ≈ 1.67% → oportunidade válida
     *
     * Invariante: [HedgedExecutionService.executePairHedgedTrade] chamado 1×;
     *             [HedgedExecutionService.recordShadowEntry] NUNCA chamado.
     */
    @Test
    fun `should_neverRecordShadow_when_executionEnabled_and_tradeDispatched_spot`() {
        every { toggleService.isExecutionEnabled } returns true
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns
            HedgeResult(success = true, dexTxHash = "0xabc", cexOrderId = "okx-001", netProfitUsd = BigDecimal("0.50"))

        buildSpotEngine().evaluate()

        verify(exactly = 0) {
            hedged.recordShadowEntry(any(), any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 1) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
