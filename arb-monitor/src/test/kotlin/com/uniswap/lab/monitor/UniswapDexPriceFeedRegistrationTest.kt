package com.uniswap.lab.monitor

import com.uniswap.lab.core.execution.TransactionFactory
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Valida que o UniswapDexPriceFeed só registra pares UNISWAP_V4 — pares V3
 * emitem Swap na própria pool, não no PoolManager, logo manter a subscrição
 * com a lista deles só queima RU do Chainstack sem nunca entregar evento útil.
 */
class UniswapDexPriceFeedRegistrationTest {

    private val txFactory = mockk<TransactionFactory>().also {
        every { it.computePoolId(any(), any(), any(), any(), any()) } returns ByteArray(32) { 0x42 }
    }

    private fun newFeed() = UniswapDexPriceFeed(
        // rpcUrl em branco: connect() faz early return antes de abrir WebSocket,
        // isolando o teste do comportamento de rede.
        rpcUrl             = "",
        poolManagerAddress = "0x498581ff718922c3f8e6a244956af099b2652b2b",
        txFactory          = txFactory,
    )

    private fun pair(id: String, protocol: DexProtocol): PairConfig = PairConfig(
        id                    = id,
        baseToken             = TokenDescriptor("ETH",  "0x4200000000000000000000000000000000000006", 18),
        quoteToken            = TokenDescriptor("USDC", "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913", 6),
        poolFee               = 500,
        poolTickSpacing       = 10,
        cexTradingProductId   = "ETH-USDC",
        cexPriceFeedProductId = "ETH-USD",
        gasReserveEth         = BigDecimal("0.001"),
        minQuoteToBuy         = BigDecimal("10"),
        minCexQuoteReserve    = BigDecimal("10"),
        minCexBaseReserve     = BigDecimal("0.01"),
        tickIntervalMs        = 500L,
        dexProtocol           = protocol,
    )

    @Test
    fun should_not_connect_when_no_v4_pairs_registered() {
        val feed = newFeed()
        feed.registerPairs(listOf(pair("LINK/USDC", DexProtocol.UNISWAP_V3)))

        assertThat(feed.registeredPairIds()).isEmpty()
        // Verifica diretamente que nenhum socket WebSocket foi aberto — economia
        // efetiva do slot WS e dos RU gastos em (re)conexão.
        assertThat(feed.isSocketConnected()).isFalse()
    }

    @Test
    fun should_connect_only_with_v4_pair_ids_when_v3_pairs_present() {
        val feed = newFeed()
        feed.registerPairs(
            listOf(
                pair("LINK/USDC", DexProtocol.UNISWAP_V3),
                pair("ETH/USDC",  DexProtocol.UNISWAP_V4),
                pair("AAVE/USDC", DexProtocol.UNISWAP_V3),
            )
        )

        assertThat(feed.registeredPairIds()).containsExactly("ETH/USDC")
    }

    @Test
    fun should_stay_disconnected_when_register_pairs_called_with_empty_list() {
        val feed = newFeed()
        feed.registerPairs(emptyList())

        assertThat(feed.registeredPairIds()).isEmpty()
        assertThat(feed.isSocketConnected()).isFalse()
    }
}
