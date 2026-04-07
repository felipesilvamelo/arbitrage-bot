package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.dex.DexSwapPort
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Testes invariantes do [DexAdapterRegistry].
 *
 * Cobre:
 *  - Roteamento correto por [DexProtocol]
 *  - Falha rápida quando protocolo não tem adapter registrado
 *  - [activeProtocols] retorna conjunto correto de protocolos
 */
class DexAdapterRegistryTest {

    private val v4Adapter = mockk<DexSwapPort>(relaxed = true).also {
        every { it.protocol } returns DexProtocol.UNISWAP_V4
    }
    private val v3Adapter = mockk<DexSwapPort>(relaxed = true).also {
        every { it.protocol } returns DexProtocol.UNISWAP_V3
    }

    private val linkPair = PairConfig(
        id                    = "LINK/USDC",
        baseToken             = TokenDescriptor("LINK", "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "LINK-USDT",
        cexPriceFeedProductId = "LINK-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("20"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0"),
        tickIntervalMs        = 2000L,
        tradeSizeUsd          = BigDecimal("100"),
        enabled               = true,
        dexProtocol           = DexProtocol.UNISWAP_V3,
    )

    private val ethPair = PairConfig(
        id                    = "ETH/USDC",
        baseToken             = TokenDescriptor("ETH", "0x0000000000000000000000000000000000000000", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDT",
        cexPriceFeedProductId = "ETH-USDT",
        gasReserveEth         = BigDecimal("0.01"),
        minQuoteToBuy         = BigDecimal("20"),
        minCexQuoteReserve    = BigDecimal("20"),
        minCexBaseReserve     = BigDecimal("0"),
        tickIntervalMs        = 500L,
        tradeSizeUsd          = BigDecimal("100"),
        enabled               = true,
        dexProtocol           = DexProtocol.UNISWAP_V4,
    )

    // ─── Roteamento correto por protocolo ────────────────────────────────────

    @Test
    fun `should_returnV4Adapter_when_pairProtocolIsUniswapV4`() {
        val registry = DexAdapterRegistry(listOf(v4Adapter, v3Adapter))
        assertThat(registry.forPair(ethPair)).isSameAs(v4Adapter)
    }

    @Test
    fun `should_returnV3Adapter_when_pairProtocolIsUniswapV3`() {
        val registry = DexAdapterRegistry(listOf(v4Adapter, v3Adapter))
        assertThat(registry.forPair(linkPair)).isSameAs(v3Adapter)
    }

    // ─── Falha rápida quando protocolo sem adapter ───────────────────────────

    @Test
    fun `should_throwIllegalStateException_when_v3ProtocolHasNoAdapter`() {
        // Apenas V4 registrado — V3 deve falhar com mensagem clara
        val registryV4Only = DexAdapterRegistry(listOf(v4Adapter))
        assertThatThrownBy { registryV4Only.forPair(linkPair) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("UNISWAP_V3")
            .hasMessageContaining(linkPair.id)
    }

    @Test
    fun `should_throwIllegalStateException_when_v4ProtocolHasNoAdapter`() {
        // Apenas V3 registrado — ETH/USDC (V4) deve falhar
        val registryV3Only = DexAdapterRegistry(listOf(v3Adapter))
        assertThatThrownBy { registryV3Only.forPair(ethPair) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("UNISWAP_V4")
    }

    // ─── activeProtocols ─────────────────────────────────────────────────────

    @Test
    fun `should_returnBothProtocols_when_bothAdaptersRegistered`() {
        val registry = DexAdapterRegistry(listOf(v4Adapter, v3Adapter))
        assertThat(registry.activeProtocols())
            .containsExactlyInAnyOrder(DexProtocol.UNISWAP_V4, DexProtocol.UNISWAP_V3)
    }

    @Test
    fun `should_returnOnlyV4_when_onlyV4AdapterRegistered`() {
        val registry = DexAdapterRegistry(listOf(v4Adapter))
        assertThat(registry.activeProtocols())
            .containsExactly(DexProtocol.UNISWAP_V4)
    }

    @Test
    fun `should_returnEmptySet_when_noAdaptersRegistered`() {
        val registry = DexAdapterRegistry(emptyList())
        assertThat(registry.activeProtocols()).isEmpty()
    }
}
