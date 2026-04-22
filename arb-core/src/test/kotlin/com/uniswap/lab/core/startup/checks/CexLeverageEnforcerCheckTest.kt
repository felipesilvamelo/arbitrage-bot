package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.BinanceTradeClient
import com.uniswap.lab.cex.OkxTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes de [CexLeverageEnforcerCheck] (Onda 2 — leverage 2x).
 *
 * Garante que o enforcer:
 *  1. Chama `setLeverage` por instrumento PERP, com o valor lido do banco (V33).
 *  2. Pula pares SPOT (não há leverage em conta spot).
 *  3. Falha o check quando `setLeverage` retorna `false`.
 *  4. Sanitiza valores inválidos (leverage <= 0 → 1x).
 */
class CexLeverageEnforcerCheckTest {

    private val provider = mockk<PairConfigProvider>()
    private val okx      = mockk<OkxTradeClient>(relaxed = true)
    private val binance  = mockk<BinanceTradeClient>(relaxed = true)

    private fun pair(
        id: String,
        candidates: List<CexExchangeConfig>,
    ) = PairConfig(
        id                    = id,
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDT", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = candidates.first().productId,
        cexPriceFeedProductId = candidates.first().productId,
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0.005"),
        tickIntervalMs        = 500L,
        enabled               = true,
        cexCandidates         = candidates,
    )

    @Test
    fun `seta leverage do banco por instrumento PERP na OKX`() {
        every { provider.activePairs() } returns listOf(
            pair("ETH/USDT-PERP", listOf(
                CexExchangeConfig("OKX", "ETH-USDT-SWAP", CexTradeType.PERP, leverage = 2)
            )),
            pair("BTC/USDT-PERP", listOf(
                CexExchangeConfig("OKX", "BTC-USDT-SWAP", CexTradeType.PERP, leverage = 2)
            )),
        )
        every { okx.ensureHedgeMode() } returns true
        every { okx.setLeverage(any(), any()) } returns true
        every { okx.getLeverage(any()) } returns 1

        val check = CexLeverageEnforcerCheck(provider, okx, null, executionEnabled = true)
        val result = check.run()

        assertThat(result.passed).isTrue()
        verify(exactly = 1) { okx.setLeverage("ETH-USDT-SWAP", leverage = 2) }
        verify(exactly = 1) { okx.setLeverage("BTC-USDT-SWAP", leverage = 2) }
    }

    @Test
    fun `pula pares SPOT sem chamar setLeverage`() {
        every { provider.activePairs() } returns listOf(
            pair("ETH/USDT-SPOT", listOf(
                CexExchangeConfig("OKX", "ETH-USDT", CexTradeType.SPOT, leverage = 2)
            )),
        )

        val check = CexLeverageEnforcerCheck(provider, okx, null, executionEnabled = true)
        val result = check.run()

        assertThat(result.passed).isTrue()
        verify(exactly = 0) { okx.setLeverage(any(), any()) }
        verify(exactly = 0) { okx.ensureHedgeMode() }
    }

    @Test
    fun `falha check quando setLeverage retorna false`() {
        every { provider.activePairs() } returns listOf(
            pair("ETH/USDT-PERP", listOf(
                CexExchangeConfig("OKX", "ETH-USDT-SWAP", CexTradeType.PERP, leverage = 2)
            )),
        )
        every { okx.ensureHedgeMode() } returns true
        every { okx.getLeverage(any()) } returns 1
        every { okx.setLeverage(any(), any()) } returns false

        val check = CexLeverageEnforcerCheck(provider, okx, null, executionEnabled = true)
        val result = check.run()

        assertThat(result.passed).isFalse()
        assertThat(result.message).contains("falha ao setar leverage 2x")
    }

    @Test
    fun `leverage zero eh sanitizado para 1x antes de chamar setLeverage`() {
        every { provider.activePairs() } returns listOf(
            pair("ETH/USDT-PERP", listOf(
                CexExchangeConfig("OKX", "ETH-USDT-SWAP", CexTradeType.PERP, leverage = 0)
            )),
        )
        every { okx.ensureHedgeMode() } returns true
        every { okx.getLeverage(any()) } returns 1
        every { okx.setLeverage(any(), any()) } returns true

        val check = CexLeverageEnforcerCheck(provider, okx, null, executionEnabled = true)
        check.run()

        verify(exactly = 1) { okx.setLeverage("ETH-USDT-SWAP", leverage = 1) }
    }

    @Test
    fun `seta leverage e cross margin na BINANCE`() {
        every { provider.activePairs() } returns listOf(
            pair("ETH/USDT-PERP", listOf(
                CexExchangeConfig("BINANCE", "ETHUSDT", CexTradeType.PERP, leverage = 2)
            )),
        )
        every { binance.ensureHedgeMode() } returns true
        every { binance.setLeverage(any(), any()) } returns true
        every { binance.setMarginType(any(), any()) } returns true

        val check = CexLeverageEnforcerCheck(provider, okx, binance, executionEnabled = true)
        val result = check.run()

        assertThat(result.passed).isTrue()
        verify(exactly = 1) { binance.setLeverage("ETHUSDT", leverage = 2) }
        verify(exactly = 1) { binance.setMarginType("ETHUSDT", marginType = "CROSSED") }
        verify(exactly = 1) { binance.registerFuturesSymbol("ETHUSDT") }
    }
}
