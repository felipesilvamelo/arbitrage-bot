package com.uniswap.lab.cex

import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import java.math.BigDecimal

/**
 * Testes invariantes do [CexFeeProvider] multi-exchange.
 *
 * Invariantes verificadas:
 *  1. getTakerFeeRate(exchangeId) retorna a taxa da exchange correta
 *  2. Taxas de OKX e Binance são independentes — uma não contamina a outra
 *  3. Exchange desconhecida retorna DEFAULT_FEE (0.05%) sem lançar exceção
 *  4. Cache por exchange: refresh só chama o cliente da exchange solicitada
 *
 * Nota: o [CexFeeProvider] chama [CexTradeClient.getTakerFeeRate] com instType e instId
 * explícitos (ex: instType="SWAP", instId="ETH-USDT" para OKX). Os mocks devem usar
 * any() para capturar qualquer combinação de argumentos.
 */
class CexFeeProviderInvariantTest {

    private val okxClient        = mockk<CexTradeClient>()
    private val binanceClient    = mockk<CexTradeClient>()
    private val registry         = mockk<CexClientRegistry>()
    private val registryProvider = mockk<ObjectProvider<CexClientRegistry>>()

    private lateinit var feeProvider: CexFeeProvider

    @BeforeEach
    fun setup() {
        every { registry.getClient("OKX") }     returns okxClient
        every { registry.getClient("BINANCE") } returns binanceClient
        every { registry.getClient("UNKNOWN") } returns null
        every { registry.enabledExchangeIds() } returns setOf("OKX", "BINANCE")
        every { registryProvider.getObject() }  returns registry

        feeProvider = CexFeeProvider(registryProvider)
    }

    /**
     * Invariante 1 — Taxa de cada exchange é retornada corretamente.
     */
    @Test
    fun `getTakerFeeRate retorna taxa correta por exchange`() {
        every { okxClient.getTakerFeeRate(any(), any()) }    returns BigDecimal("0.0005")  // 0.05%
        every { binanceClient.getTakerFeeRate(any(), any()) } returns BigDecimal("0.001")  // 0.10%

        assertThat(feeProvider.getTakerFeeRate("OKX"))
            .`as`("OKX deve retornar 0.0005")
            .isEqualByComparingTo(BigDecimal("0.0005"))

        assertThat(feeProvider.getTakerFeeRate("BINANCE"))
            .`as`("Binance deve retornar 0.001")
            .isEqualByComparingTo(BigDecimal("0.001"))
    }

    /**
     * Invariante 2 — Taxas são independentes entre exchanges.
     * Atualizar OKX não altera a taxa da Binance.
     */
    @Test
    fun `taxas de OKX e Binance sao independentes`() {
        every { okxClient.getTakerFeeRate(any(), any()) }    returns BigDecimal("0.0003")
        every { binanceClient.getTakerFeeRate(any(), any()) } returns BigDecimal("0.0008")

        val okxFee    = feeProvider.getTakerFeeRate("OKX")
        val binanceFee = feeProvider.getTakerFeeRate("BINANCE")

        assertThat(okxFee).isNotEqualByComparingTo(binanceFee)
        assertThat(okxFee).isEqualByComparingTo(BigDecimal("0.0003"))
        assertThat(binanceFee).isEqualByComparingTo(BigDecimal("0.0008"))
    }

    /**
     * Invariante 3 — Exchange desconhecida retorna DEFAULT_FEE (0.05% perp-oriented)
     * sem lançar exceção.
     */
    @Test
    fun `exchange desconhecida retorna DEFAULT_FEE sem excecao`() {
        val fee = feeProvider.getTakerFeeRate("UNKNOWN")

        assertThat(fee)
            .`as`("exchange desconhecida deve retornar fallback de 0.05% (perp-oriented)")
            .isEqualByComparingTo(BigDecimal("0.0005"))
    }

    /**
     * Invariante 4 — refresh(exchangeId) só chama o cliente da exchange solicitada.
     * OKX não deve ser chamada quando fazemos refresh da Binance.
     */
    @Test
    fun `refresh apenas chama o cliente da exchange solicitada`() {
        every { binanceClient.getTakerFeeRate(any(), any()) } returns BigDecimal("0.0006")

        feeProvider.refresh("BINANCE")

        verify(exactly = 1) { binanceClient.getTakerFeeRate(any(), any()) }
        verify(exactly = 0) { okxClient.getTakerFeeRate(any(), any()) }
    }
}
