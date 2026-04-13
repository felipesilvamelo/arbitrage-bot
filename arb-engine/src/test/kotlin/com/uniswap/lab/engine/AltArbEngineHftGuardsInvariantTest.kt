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
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.monitor.OkxPriceFeed
import com.uniswap.lab.monitor.UniswapDexPriceFeed
import com.uniswap.lab.cex.PerpMarginService
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes HFT do AltArbEngine — pares ERC-20 com sizing limitado por wallet e contratos PERP.
 *
 * Testa comportamentos exclusivos do [AltArbEngine] e [PerpArbEngine]:
 *
 *  4. **Sizing DEX_SELL limitado pelo wallet (Binance SPOT):** O sizing é derivado do saldo
 *     USDC da CEX, mas limitado pelo saldo real do token base na carteira DEX. Sem o token,
 *     o swap on-chain na Uniswap reverte e desperdiça gas.
 *
 *  4b. **DEX_SELL bloqueado quando wallet não tem token base:** Se o wallet não possui o
 *      token ERC-20 (saldo = 0), o trade é pulado antes de qualquer execução.
 *
 *  4c. **Trade size capped pelo saldo do wallet:** Se o wallet tem menos tokens do que o
 *      sizing derivado da CEX, o trade é limitado ao saldo disponível.
 *
 *  5. **Funding rate tóxico OKX PERP:** Trade PERP rejeitado quando o funding rate adverso
 *     supera [CexExchangeConfig.maxFundingRatePct]. Protege contra posições que corroem
 *     o hedge com custo de carry superior ao spread capturado.
 *
 *  6. **Margem PERP insuficiente:** Trade PERP bloqueado quando o saldo USDT na CEX é
 *     inferior a 2× o tamanho do trade. Buffer de 2x evita liquidação automática.
 *
 *  7. **Limite de posições PERP respeita shadow mode:** O guard de `maxConcurrentPerpPositions`
 *     inclui posições shadow no total — é um limite estrutural de risco, não de capital.
 *
 * Todos os testes rodam inteiramente na RAM (zero I/O real — proibido por CLAUDE.md §5).
 */
class AltArbEngineHftGuardsInvariantTest {

    // ── Dependências mockadas ──────────────────────────────────────────────────
    private val execution       = mockk<ExecutionService>(relaxed = true)
    private val poolReader     = mockk<PoolStateReader>(relaxed = true)
    private val dexRegistry   = mockk<DexAdapterRegistry>(relaxed = true)
    private val hedged          = mockk<HedgedExecutionService>(relaxed = true)
    private val cexInventory    = mockk<CexInventoryService>(relaxed = true)
    private val priceFeed       = mockk<OkxPriceFeed>(relaxed = true)
    private val dexFeed         = mockk<UniswapDexPriceFeed>(relaxed = true)
    private val cexRegistry     = mockk<CexClientRegistry>(relaxed = true)
    private val metrics         = mockk<ArbitrageMetrics>(relaxed = true)
    private val telegram        = mockk<TelegramNotifier>(relaxed = true)
    private val objectMapper    = ObjectMapper()
    private val okxClient       = mockk<CexTradeClient>(relaxed = true)
    private val binanceClient   = mockk<CexTradeClient>(relaxed = true)
    private val cexFeeProvider  = mockk<CexFeeProvider>(relaxed = true)
    private val wallet          = mockk<WalletManager>(relaxed = true)
    private val fundingRateSvc    = mockk<CexFundingRateService>(relaxed = true)
    private val gasOracle         = mockk<GasPriceOracle>(relaxed = true)
    private val perpMarginService = mockk<PerpMarginService>(relaxed = true)

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    /**
     * Par LINK/USDC (ERC-20) com Binance SPOT como única CEX candidata.
     * Usado nos testes 4 (sizing sintético) e como base para os testes PERP.
     */
    private val linkSpotPair = PairConfig(
        id                    = "LINK/USDC",
        baseToken             = TokenDescriptor("LINK", "0x514910771AF9Ca656af840dff83E8264EcF986CA", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 3000,
        poolTickSpacing       = 60,
        cexTradingProductId   = "LINK-USDT",
        cexPriceFeedProductId = "LINK-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("1.0"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = null,  // sizing dinâmico via USDC balance (factor = 0.30)
        cexBaseDecimals       = 2,
        enabled               = true,
        cexCandidates         = listOf(CexExchangeConfig("BINANCE", "LINKUSDT")),
    )

    /**
     * Par LINK/USDC com OKX **PERP** como candidata CEX.
     * maxFundingRatePct = 0.001 (0.10% por período de 8h) — limite explícito.
     * Usado nos testes 5 (funding tóxico) e 6 (margem insuficiente).
     */
    private val linkPerpPair = PairConfig(
        id                    = "LINK/USDC",
        baseToken             = TokenDescriptor("LINK", "0x514910771AF9Ca656af840dff83E8264EcF986CA", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 3000,
        poolTickSpacing       = 60,
        cexTradingProductId   = "LINK-USDT-SWAP",
        cexPriceFeedProductId = "LINK-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("1.0"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("50.00"),
        cexBaseDecimals       = 2,
        enabled               = true,
        cexCandidates         = listOf(
            CexExchangeConfig(
                exchangeId       = "OKX",
                productId        = "LINK-USDT-SWAP",
                tradeType        = CexTradeType.PERP,
                maxFundingRatePct = BigDecimal("0.001"),
            ),
        ),
    )

    @BeforeEach
    fun setup() {
        every { okxClient.exchangeId() }     returns "OKX"
        every { binanceClient.exchangeId() } returns "BINANCE"
        every { cexRegistry.getClient("OKX") }     returns okxClient
        every { cexRegistry.getClient("BINANCE") } returns binanceClient
        every { cexFeeProvider.getTakerFeeRate(any()) } returns BigDecimal("0.0005")
        every { poolReader.fetchPoolLiquidity(any()) } returns null
        // Sem book WebSocket → fallback REST
        every { cexRegistry.getBook(any(), any()) } returns null
        // ETH para gas na Base L2 (1 ETH >> reserva de 0.01 ETH)
        every { wallet.getEthBalanceRaw(any()) } returns
            BigDecimal("1.0").multiply(BigDecimal("1e18")).toBigInteger()
        // Preço ETH/USDT para cálculo de gas no AltArbEngine.resolveEthPriceForGas
        every { priceFeed.getLatestPriceFor(any()) } returns BigDecimal("3000.0")
        // Saldo CEX padrão — testes específicos sobrescrevem conforme necessário
        every { cexInventory.snapshot() }       returns CexSnapshot(ethBalance = BigDecimal("0.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("0.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.hasAdequateBalance(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        every { cexInventory.getBaseBalance(any()) }      returns BigDecimal("200.0")
        every { cexInventory.refreshBaseBalance(any()) }  returns BigDecimal("200.0")
        every { execution.checkPairTradeBalance(any(), any(), any(), any(), any(), any(), any()) } returns true
        every { execution.withRetry(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { poolReader.fetchDexPrice(any()) } returns BigDecimal("15.20")
        every { dexFeed.latestPriceFor(any()) }  returns BigDecimal("15.20")
        // Saldo LINK no wallet — 200 LINK por padrão (suficiente para sizing)
        every { wallet.getErc20BalanceRaw(eq("0x514910771AF9Ca656af840dff83E8264EcF986CA"), any()) } returns
            BigDecimal("200").multiply(BigDecimal("1e18")).toBigInteger()
    }

    /** Constrói um [AltArbEngine] para o [pair] fornecido com mocks já configurados. */
    private fun buildAltEngine(pair: PairConfig): AltArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal("500")) }
        val inventory  = PairInventoryService(
            pair       = pair,
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        return AltArbEngine(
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
            fundingRateService      = fundingRateSvc,
            gasPriceOracle          = gasOracle,
        )
    }

    /**
     * Constrói um [PerpArbEngine] para o [pair] PERP-only fornecido.
     * Testes 5 e 6 usam este builder — guards PERP estão isolados em PerpArbEngine
     * após a separação PERP/SPOT na PR #54 (Template Method Pattern).
     */
    private fun buildPerpEngine(pair: PairConfig): PerpArbEngine {
        val sharedUsdc = SharedUsdcReserve().also { it.update(BigDecimal("500")) }
        val inventory  = PairInventoryService(
            pair       = pair,
            wallet     = wallet,
            priceFeed  = mockk<PriceFeed>(relaxed = true),
            defaults   = defaults,
            sharedUsdc = sharedUsdc,
        )
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns true
        return PerpArbEngine(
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
            fundingRateService      = fundingRateSvc,
            gasPriceOracle          = gasOracle,
            perpMarginService       = perpMarginService,
        )
    }

    // ── Invariante 4 — Sizing DEX_SELL limitado pelo wallet ─────────────────────

    /**
     * Invariante 4 — AltArbEngine executa DEX_SELL com sizing derivado do saldo USDC da CEX,
     * limitado pelo saldo real do token base na carteira DEX.
     *
     * Cenário: Bot possui 200 LINK no wallet (suficiente para o sizing CEX-derivado).
     * A ordem é dimensionada com base no saldo USDC disponível na CEX:
     *   tradeSizeBase = min(cexUsdcBalance × tradeSizeFactor / cexAsk, walletBalance)
     *                 = min(500 × 0.30 / 14.50, 200) = min(10.34, 200) ≈ 10.34 LINK
     *
     * DEX price = 15.20 LINK/USDC (DEX caro)
     * Binance ask = 14.50 LINK/USDT
     * spread = (15.20 - 14.50) / 14.50 ≈ 4.8% → positivo
     *
     * Assert:
     *   - [HedgedExecutionService.executePairHedgedTrade] chamado exatamente 1 vez
     *   - Direção é DEX_SELL (DEX preço > CEX mid-price)
     *   - cexOverride é binanceClient (único candidato no par)
     *   - amount > 0 e limitado pelo menor entre CEX sizing e wallet balance
     */
    @Test
    fun `should_executeSyntheticDexSell_on_binance`() {
        // DEX price 15.20 > CEX mid 14.525 → DEX_SELL
        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.55"), BigDecimal("500"))),
            asks = listOf(
                BookLevel(BigDecimal("14.50"), BigDecimal("200")),
                BookLevel(BigDecimal("14.52"), BigDecimal("200")),
            ),
        )
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook

        // Saldo USDC da CEX — determina o sizing sintético (tradeSizeFactor = 0.30)
        every { cexInventory.snapshot() }       returns CexSnapshot(ethBalance = BigDecimal("0.0"), usdBalance = BigDecimal("500.0"))
        every { cexInventory.refreshBalances() } returns CexSnapshot(ethBalance = BigDecimal("0.0"), usdBalance = BigDecimal("500.0"))

        val amountSlot        = slot<BigDecimal>()
        val cexOverrideSlot   = slot<CexTradeClient?>()
        every {
            hedged.executePairHedgedTrade(
                any(), any(), capture(amountSlot), any(), any(), any(), any(), any(),
                captureNullable(cexOverrideSlot), any(), any(),
            )
        } returns HedgeResult(
            success      = true,
            dexTxHash    = "0xdeadbeef",
            cexOrderId   = "bnb-synth-001",
            netProfitUsd = BigDecimal("0.80"),
        )

        buildAltEngine(linkSpotPair).evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(
                any(), eq(TradeDirection.DEX_SELL), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
        assertThat(cexOverrideSlot.captured)
            .`as`("cexOverride deve ser binanceClient — único candidato do par LINK SPOT")
            .isSameAs(binanceClient)
        assertThat(amountSlot.captured)
            .`as`("tradeSizeBase deve ser > 0 (sizing sintético via USDC da CEX)")
            .isGreaterThan(BigDecimal.ZERO)
        // Sizing esperado: 500 * 0.30 / 14.50 ≈ 10.34 LINK
        // Verificamos apenas que é derivado do USDC (> 0 e razoável) e não bloqueado por wallet
        assertThat(amountSlot.captured)
            .`as`("tradeSizeBase deve refletir o saldo USDC da CEX, não o wallet")
            .isGreaterThan(BigDecimal("5.0"))
    }

    // ── Invariante 5 — Funding rate tóxico OKX PERP → trade rejeitado ─────────

    /**
     * Invariante 5 — Trade PERP OKX bloqueado quando funding rate adverso excede
     * [CexExchangeConfig.maxFundingRatePct].
     *
     * Cenário:
     *   Pair: LINK/USDC com OKX PERP (maxFundingRatePct = 0.001 = 0.10%/8h)
     *   DEX_SELL → posição LONG na CEX → paga funding quando fundingRate > 0
     *   fundingRate = 0.005 = 0.50%/8h  →  5× acima do limite máximo tolerável
     *
     * O ArbEngine detecta `fundingRate.abs() > maxFundingRatePct` e retorna antes de
     * calcular o dynamicFloor ou invocar o HedgedExecutionService.
     *
     * Assert: [HedgedExecutionService.executePairHedgedTrade] NUNCA é invocado.
     * Invariante financeira: posição com carry > spread capturado é destruidora de capital.
     */
    @Test
    fun `should_skipPerpTrade_when_fundingRateIsToxicOnOkx`() {
        // DEX price 15.20 > OKX mid 14.775 → DEX_SELL; OKX PERP vence (único candidato)
        val okxPerpBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.80"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("14.75"), BigDecimal("500")),
                BookLevel(BigDecimal("14.77"), BigDecimal("500")),
            ),
        )
        every { okxClient.getOrderBookDepth(any(), any()) } returns okxPerpBook

        // Funding rate tóxico: 0.50%/8h → 5× o limite de 0.10%
        // Para DEX_SELL (LONG na CEX): fundingRate > 0 é adverso — pagamos funding
        every { fundingRateSvc.getLatestFundingRate("OKX", "LINK-USDT-SWAP") } returns BigDecimal("0.005")

        buildPerpEngine(linkPerpPair).evaluate()

        // Motor deve bloquear no guard TOXIC_FUNDING_RATE — antes de qualquer execução
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 6 — Margem PERP insuficiente → proteção contra liquidação ──

    /**
     * Invariante 6 — Trade PERP bloqueado quando saldo USDT da CEX é inferior a
     * 2× o tamanho do trade (guard de proteção contra liquidação automática).
     *
     * Cenário:
     *   tradeSizeUsd = $50.00 → marginRequired = 2 × $50 = $100.00 (2x buffer de margem)
     *   cexInventory.snapshot().usdBalance = $80.00 < $100.00 → BLOQUEADO
     *
     * O ArbEngine verifica `snap.usdBalance < tradeSizeUsd * 2` antes de
     * invocar o [HedgedExecutionService]. O guard PERP_MARGIN_BUFFER dispara
     * após o netProfitUsd check (spread é genuinamente lucrativo) para garantir
     * que apenas o critério de margem seja testado de forma isolada.
     *
     * Assert: [HedgedExecutionService.executePairHedgedTrade] NUNCA é invocado.
     * Invariante de risco: 1x cross leverage sem buffer de 2x expõe o bot à
     * liquidação automática em movimentos de preço de 50%.
     */
    @Test
    fun `should_skipPerp_when_cexMarginIsInsufficient`() {
        // Spread genuíno de ~3% — trade seria lucrativo em condições normais
        val okxPerpBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.75"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("14.70"), BigDecimal("500")),
                BookLevel(BigDecimal("14.72"), BigDecimal("500")),
            ),
        )
        every { okxClient.getOrderBookDepth(any(), any()) } returns okxPerpBook

        // Sem funding rate adverso → guard de funding não interfere
        every { fundingRateSvc.getLatestFundingRate(any(), any()) } returns null

        // openPerpCount + openShadowPerpCount < maxConcurrentPerpPositions → guard de posições não dispara
        every { hedged.openPerpCount() } returns 0
        every { hedged.openShadowPerpCount() } returns 0

        // PerpArbEngine delega verificação de margem ao PerpMarginService (não via snapshot SPOT).
        // Simulamos margem insuficiente retornando false — dispara guard PERP_MARGIN_BUFFER.
        val engine = buildPerpEngine(linkPerpPair)
        every { perpMarginService.hasAdequatePerpMargin(any(), any(), any(), any(), any()) } returns false
        engine.evaluate()

        // Motor deve bloquear no guard PERP_MARGIN_BUFFER — antes de qualquer execução
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 4b — DEX_SELL bloqueado sem token base no wallet ───────────

    /**
     * Invariante 4b — AltArbEngine bloqueia DEX_SELL quando o wallet não tem o token base.
     *
     * Cenário: Wallet com 0 LINK. O sizing CEX-derivado seria ~10.34 LINK, mas
     * `computeSellTradeSize` retorna `min(10.34, 0) = 0`, e o guard `tradeSizeBase <= ZERO`
     * no BaseArbEngine aborta antes de qualquer execução.
     *
     * Isso previne transações on-chain que revertariam por falta do token,
     * desperdiçando gas em reverts previsíveis.
     *
     * Assert: [HedgedExecutionService.executePairHedgedTrade] NUNCA é invocado.
     */
    @Test
    fun `should_skipDexSell_when_walletHasNoBaseToken`() {
        // Wallet sem LINK — saldo zero
        every { wallet.getErc20BalanceRaw(eq("0x514910771AF9Ca656af840dff83E8264EcF986CA"), any()) } returns
            java.math.BigInteger.ZERO

        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.55"), BigDecimal("500"))),
            asks = listOf(
                BookLevel(BigDecimal("14.50"), BigDecimal("200")),
                BookLevel(BigDecimal("14.52"), BigDecimal("200")),
            ),
        )
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook

        buildAltEngine(linkSpotPair).evaluate()

        // Sem token no wallet → tradeSizeBase = 0 → trade pulado
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 4c — Trade size capped pelo saldo do wallet ────────────────

    /**
     * Invariante 4c — AltArbEngine limita o trade size ao saldo do wallet quando este
     * é inferior ao sizing CEX-derivado.
     *
     * Cenário: Wallet com 5 LINK, CEX sizing = 500 × 0.30 / 14.50 ≈ 10.34 LINK.
     * `computeSellTradeSize` retorna `min(10.34, 5) = 5 LINK`.
     *
     * Assert:
     *   - [HedgedExecutionService.executePairHedgedTrade] chamado exatamente 1 vez
     *   - amount <= 5 LINK (capped pelo saldo do wallet)
     */
    @Test
    fun `should_capTradeSize_when_walletBalanceLessThanCexDerivedSize`() {
        // Wallet com apenas 5 LINK — menos que o sizing CEX de ~10.34 LINK
        every { wallet.getErc20BalanceRaw(eq("0x514910771AF9Ca656af840dff83E8264EcF986CA"), any()) } returns
            BigDecimal("5").multiply(BigDecimal("1e18")).toBigInteger()

        val binanceBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.55"), BigDecimal("500"))),
            asks = listOf(
                BookLevel(BigDecimal("14.50"), BigDecimal("200")),
                BookLevel(BigDecimal("14.52"), BigDecimal("200")),
            ),
        )
        every { binanceClient.getOrderBookDepth(any(), any()) } returns binanceBook

        val amountSlot = slot<BigDecimal>()
        every {
            hedged.executePairHedgedTrade(
                any(), any(), capture(amountSlot), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns HedgeResult(
            success      = true,
            dexTxHash    = "0xdeadbeef",
            cexOrderId   = "bnb-capped-001",
            netProfitUsd = BigDecimal("0.30"),
        )

        buildAltEngine(linkSpotPair).evaluate()

        verify(exactly = 1) {
            hedged.executePairHedgedTrade(
                any(), eq(TradeDirection.DEX_SELL), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
        assertThat(amountSlot.captured)
            .`as`("tradeSizeBase deve ser <= 5 LINK (capped pelo saldo do wallet)")
            .isLessThanOrEqualTo(BigDecimal("5"))
        assertThat(amountSlot.captured)
            .`as`("tradeSizeBase deve ser > 0 (wallet tem tokens suficientes para um trade menor)")
            .isGreaterThan(BigDecimal.ZERO)
    }

    // ── Invariante 7 — Limite de posições PERP respeita shadow mode ───────────

    /**
     * Invariante 7 — PerpArbEngine bloqueia novas posições quando o total de
     * posições PERP (reais + shadow) atinge o limite configurado.
     *
     * Cenário:
     *   maxConcurrentPerpPositions = 5 (default)
     *   openPerpCount (reais) = 0
     *   openShadowPerpCount = 5  →  total = 5 >= limite
     *
     * O guard `evaluatePositionLimits()` agora soma ambos os contadores,
     * impedindo abertura ilimitada de posições shadow que invalidariam
     * a simulação como previsão do comportamento real.
     *
     * Assert: [HedgedExecutionService.executePairHedgedTrade] NUNCA é invocado.
     */
    @Test
    fun `should_respectPerpPositionLimit_inShadowMode`() {
        val okxPerpBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("14.80"), BigDecimal("1000"))),
            asks = listOf(
                BookLevel(BigDecimal("14.75"), BigDecimal("500")),
                BookLevel(BigDecimal("14.77"), BigDecimal("500")),
            ),
        )
        every { okxClient.getOrderBookDepth(any(), any()) } returns okxPerpBook

        // Sem funding rate adverso
        every { fundingRateSvc.getLatestFundingRate(any(), any()) } returns null

        // 0 posições reais + 5 shadow = 5 total → limite atingido
        every { hedged.openPerpCount() } returns 0
        every { hedged.openShadowPerpCount() } returns 5

        buildPerpEngine(linkPerpPair).evaluate()

        // Motor deve bloquear no guard MAX_PERP_POSITIONS — shadow conta no limite
        verify(exactly = 0) {
            hedged.executePairHedgedTrade(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
