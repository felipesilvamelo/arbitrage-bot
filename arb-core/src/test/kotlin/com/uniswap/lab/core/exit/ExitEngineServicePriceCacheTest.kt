package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexFeeProvider
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.DexAdapterRegistry
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.dex.DexSwapPort
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Valida que [ExitEngineService.fetchDexPrice] reusa o preço DEX cacheado dentro
 * da janela de TTL (30s), evitando repetir `eth_call` por posição a cada tick de 5s.
 *
 * O teste injeta uma fonte de tempo determinística via o parâmetro opcional
 * `nowMillis` do construtor, evitando `mockkStatic(System::class)` (que é frágil
 * em JDKs onde o ByteBuddy bundled pelo MockK não consegue instrumentar a JDK core).
 */
class ExitEngineServicePriceCacheTest {

    private val hedgeRepo      = mockk<HedgeRepository>(relaxed = true)
    private val pairProvider   = mockk<PairConfigProvider>(relaxed = true)
    private val poolReader     = mockk<PoolStateReader>(relaxed = true)
    private val dexAdapter     = mockk<DexSwapPort>(relaxed = true)
    private val dexRegistry    = mockk<DexAdapterRegistry>(relaxed = true).also {
        every { it.forPair(any()) } returns dexAdapter
    }
    private val cexRegistry    = mockk<CexClientRegistry>(relaxed = true)
    private val cexFeeProvider = mockk<CexFeeProvider>(relaxed = true)
    private val hedgedExec     = mockk<HedgedExecutionService>(relaxed = true)
    private val telegram       = mockk<TelegramNotifier>(relaxed = true)
    private val gasPriceOracle = mockk<GasPriceOracle>(relaxed = true)
    private val priceFeed      = mockk<PriceFeed>(relaxed = true)

    private val props = ExitEngineProperties(
        enabled               = true,
        checkIntervalMs       = 5_000L,
        minExitProfitUsd      = BigDecimal("0.50"),
        softMaxPositionAgeMs  = 14_400_000L,
        hardMaxPositionAgeMs  = 28_800_000L,
        staleClosingTimeoutMs = 60_000L,
    )

    private val linkPair = PairConfig(
        id                    = "LINK/USDC",
        baseToken             = TokenDescriptor("LINK", "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "LINK-USDC",
        cexPriceFeedProductId = "LINK-USD",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("20"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0"),
        tickIntervalMs        = 2_000L,
        dexProtocol           = DexProtocol.UNISWAP_V3,
    )

    /** Cria um service com relógio-teste que retorna os valores de [times] em ordem. */
    private fun newServiceWithClock(times: List<Long>): ExitEngineService {
        val iterator = times.iterator()
        val clock: () -> Long = { if (iterator.hasNext()) iterator.next() else times.last() }
        return ExitEngineService(
            hedgeRepo          = hedgeRepo,
            pairConfigProvider = pairProvider,
            poolReader         = poolReader,
            dexRegistry        = dexRegistry,
            cexRegistry        = cexRegistry,
            cexFeeProvider     = cexFeeProvider,
            hedgedExecution    = hedgedExec,
            props              = props,
            telegram           = telegram,
            gasPriceOracle     = gasPriceOracle,
            priceFeed          = priceFeed,
            nowMillis          = clock,
        )
    }

    @Test
    fun should_reuse_cached_dex_price_within_ttl_window() {
        every { dexAdapter.fetchPrice(linkPair) } returns BigDecimal("18.50")
        val service = newServiceWithClock(listOf(0L, 10_000L, 29_999L))

        val first  = service.fetchDexPrice(linkPair)
        val second = service.fetchDexPrice(linkPair)
        val third  = service.fetchDexPrice(linkPair)

        assertThat(first).isEqualByComparingTo("18.50")
        assertThat(second).isEqualTo(first)
        assertThat(third).isEqualTo(first)
        // TTL de 30s — 3 leituras dentro da janela reutilizam o cache populado na 1ª.
        verify(exactly = 1) { dexAdapter.fetchPrice(linkPair) }
    }

    @Test
    fun should_refetch_after_ttl_expiration() {
        every { dexAdapter.fetchPrice(linkPair) } returnsMany listOf(
            BigDecimal("18.50"),
            BigDecimal("18.75"),
        )
        val service = newServiceWithClock(listOf(0L, 31_000L))

        val first  = service.fetchDexPrice(linkPair)
        val second = service.fetchDexPrice(linkPair)

        assertThat(first).isEqualByComparingTo("18.50")
        assertThat(second).isEqualByComparingTo("18.75")
        verify(exactly = 2) { dexAdapter.fetchPrice(linkPair) }
    }
}
