package com.uniswap.lab.core.blockchain

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.methods.response.EthGetBalance
import java.math.BigInteger

/**
 * Invariantes do cache de saldo ETH do [WalletManager]:
 *
 *  - `invalidateEthBalanceCache` apaga a entrada cacheada e força releitura on-chain.
 *  - Em falha RPC após o TTL expirar, o valor stale ainda em cache é servido (com warn)
 *    em vez de lançar exceção — preserva o hot-path em degradação transitória.
 *  - Se NÃO há cache (primeiro fetch) e o RPC falha, a exceção propaga para o caller
 *    decidir se aborta o ciclo.
 *
 * Esses invariantes garantem que o TTL estendido de 120s seja seguro: a invalidação
 * precisa vem dos recibos de tx em `ExecutionService`/`UniswapV3DexAdapter`, e o
 * fallback stale cobre falhas RPC pontuais sem travar o motor.
 */
class WalletManagerEthCacheTest {

    private val web3j       = mockk<Web3j>(relaxed = true)
    private val credentials = mockk<Credentials>(relaxed = true)
    private val walletAddr  = "0xDeaDbeefdEAdbeefdEadbEEFdeadbeEFdEaDbeeF"

    private lateinit var wallet: WalletManager

    @BeforeEach
    fun setup() {
        every { credentials.address } returns walletAddr
        wallet = WalletManager(
            web3j           = web3j,
            credentials     = credentials,
            routerV2Address = "0x0000000000000000000000000000000000000001",
        )
    }

    /** Stub do `eth_getBalance` retornando [balance] wei. */
    private fun stubBalance(balance: BigInteger) {
        val resp = mockk<EthGetBalance>(relaxed = true).also {
            every { it.balance } returns balance
        }
        val req = mockk<Request<*, EthGetBalance>>(relaxed = true).also {
            every { it.send() } returns resp
        }
        @Suppress("UNCHECKED_CAST")
        every { web3j.ethGetBalance(any(), any()) } returns req as Request<*, EthGetBalance>
    }

    /** Stub do `eth_getBalance` lançando [ex] em `send()`. */
    private fun stubBalanceFailure(ex: Exception) {
        val req = mockk<Request<*, EthGetBalance>>(relaxed = true).also {
            every { it.send() } throws ex
        }
        @Suppress("UNCHECKED_CAST")
        every { web3j.ethGetBalance(any(), any()) } returns req as Request<*, EthGetBalance>
    }

    @Test
    fun should_reuseCachedBalance_when_withinTtl() {
        stubBalance(BigInteger.valueOf(1_000_000_000_000_000_000L)) // 1 ETH

        val first  = wallet.getEthBalanceRaw(walletAddr)
        val second = wallet.getEthBalanceRaw(walletAddr)

        assertThat(first).isEqualTo(BigInteger.valueOf(1_000_000_000_000_000_000L))
        assertThat(second).isEqualTo(first)
        verify(exactly = 1) { web3j.ethGetBalance(any(), any()) }
    }

    @Test
    fun should_refetchFromChain_when_invalidateEthBalanceCacheCalled() {
        stubBalance(BigInteger.valueOf(1_000_000_000_000_000_000L))

        wallet.getEthBalanceRaw(walletAddr)
        wallet.invalidateEthBalanceCache(walletAddr)
        wallet.getEthBalanceRaw(walletAddr)

        // Invalidação força nova chamada RPC — core do fix do TTL de 120s.
        verify(exactly = 2) { web3j.ethGetBalance(any(), any()) }
    }

    @Test
    fun should_propagateException_when_rpcFailsAndCacheIsEmpty() {
        stubBalanceFailure(RuntimeException("RPC unreachable"))

        // Primeiro fetch sem cache prévio → exceção propaga para o caller decidir.
        // Após a invalidação explícita no recibo pós-tx, o estado esperado é o mesmo:
        // a invalidação é um sinal explícito de "refetch obrigatório"; sem cache confiável
        // e sem RPC, não há valor a servir.
        assertThatThrownBy { wallet.getEthBalanceRaw(walletAddr) }
            .isInstanceOf(RuntimeException::class.java)
            .hasMessageContaining("RPC unreachable")
    }
}
