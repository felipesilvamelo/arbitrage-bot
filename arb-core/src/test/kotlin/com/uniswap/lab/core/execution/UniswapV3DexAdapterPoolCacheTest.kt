package com.uniswap.lab.core.execution

import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.blockchain.NonceManager
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.methods.response.EthCall
import java.math.BigDecimal

/**
 * Garante que [UniswapV3DexAdapter.resolvePoolAddress] memoiza o resultado positivo
 * da factory e evita \`eth_call\` redundantes no hot-path (fetchPrice + fetchLiquidity
 * usariam a mesma pool por par).
 */
class UniswapV3DexAdapterPoolCacheTest {

    private val web3j          = mockk<Web3j>(relaxed = true)
    private val dispatchWeb3j  = mockk<Web3j>(relaxed = true)
    private val credentials    = mockk<org.web3j.crypto.Credentials>(relaxed = true)
    private val wallet         = mockk<WalletManager>(relaxed = true)
    private val gasPriceOracle = mockk<GasPriceOracle>(relaxed = true)
    private val nonceManager   = mockk<NonceManager>(relaxed = true)

    private val defaults = ArbitrageDefaults(
        tradeSizeFactor = BigDecimal("0.30"),
        minNetProfitUsd = BigDecimal("0.01"),
        slippageBps     = 200,
    )

    private lateinit var adapter: UniswapV3DexAdapter

    private val linkAddress = "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196"
    private val usdcAddress = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
    private val poolAddress = "0xabcdef0123456789abcdef0123456789abcdef01"

    @BeforeEach
    fun setup() {
        every { credentials.address } returns "0xDeaDbeefdEAdbeefdEadbEEFdeadbeEFdEaDbeeF"
        adapter = UniswapV3DexAdapter(
            web3j              = web3j,
            dispatchWeb3j      = dispatchWeb3j,
            credentials        = credentials,
            defaults           = defaults,
            routerAddress      = "0x2626664c2603336E57B271c5C0b26F421741e481",
            factoryAddress     = "0x33128a8fC17869897dcE68Ed026d694621f6FDfD",
            wallet             = wallet,
            gasPriceOracle     = gasPriceOracle,
            nonceManager       = nonceManager,
            receiptMaxAttempts = 3,
        )
    }

    /** Helper: retorna address codificada como 32 bytes hex (20 bytes address + 12 bytes padding zero). */
    private fun stubFactoryResponse(address: String) {
        val padded = "0x" + "0".repeat(24) + address.removePrefix("0x").lowercase()
        val ethCallResponse = mockk<EthCall>(relaxed = true).also {
            every { it.hasError() } returns false
            every { it.value } returns padded
        }
        val ethCallRequest = mockk<Request<*, EthCall>>(relaxed = true).also {
            every { it.send() } returns ethCallResponse
        }
        @Suppress("UNCHECKED_CAST")
        every { web3j.ethCall(any(), any()) } returns ethCallRequest as Request<*, EthCall>
    }

    @Test
    fun should_reuse_cached_pool_address_across_fetch_price_calls() {
        stubFactoryResponse(poolAddress)

        val first  = adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)
        val second = adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)
        val third  = adapter.resolvePoolAddress(usdcAddress, linkAddress, 500) // ordem invertida

        assertThat(first).isEqualToIgnoringCase(poolAddress)
        assertThat(second).isEqualTo(first)
        assertThat(third).isEqualTo(first)  // ordem natural normaliza a chave
        verify(exactly = 1) { web3j.ethCall(any(), any()) }
    }

    @Test
    fun should_cache_per_fee_tier_independently() {
        stubFactoryResponse(poolAddress)

        adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)
        adapter.resolvePoolAddress(linkAddress, usdcAddress, 3000)
        adapter.resolvePoolAddress(linkAddress, usdcAddress, 10000)
        adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)   // reusa entrada da 1ª
        adapter.resolvePoolAddress(linkAddress, usdcAddress, 3000)  // reusa entrada da 2ª

        // 3 resoluções únicas (uma por fee tier); as 2 repetições atingem o cache.
        verify(exactly = 3) { web3j.ethCall(any(), any()) }
    }

    @Test
    fun should_evict_cache_entry_when_factory_returns_zero_address() {
        stubFactoryResponse("0x0000000000000000000000000000000000000000")

        val first  = adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)
        val second = adapter.resolvePoolAddress(linkAddress, usdcAddress, 500)

        // Ambas devem retornar null e disparar eth_call — endereços zero NÃO são
        // cacheados, permitindo que uma pool criada posteriormente seja descoberta.
        assertThat(first).isNull()
        assertThat(second).isNull()
        verify(exactly = 2) { web3j.ethCall(any(), any()) }
    }
}
