package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes de alavancagem para [CexInventoryService.hasAdequateBalance] (Onda 2 — leverage 2x).
 *
 * Cobre:
 *  - PERP DEX_BUY com leverage 2x libera 50% da margem exigida em 1x.
 *  - PERP DEX_SELL com leverage 2x aplica a mesma divisão.
 *  - SPOT DEX_BUY ignora leverage (saldo físico do base token continua sendo a métrica).
 *  - SPOT DEX_SELL ignora leverage (USDT total ainda é exigido — sem alavancagem em spot).
 */
class CexInventoryServiceLeverageInvariantTest {

    private val client  = mockk<CexTradeClient>(relaxed = true)
    private val service = CexInventoryService(client)

    @BeforeEach
    fun seed() {
        every { client.getAccountBalance("USDT") } returns BigDecimal("600")
        every { client.getAccountBalance("ETH")  } returns BigDecimal.ZERO
        service.refreshBalances()
    }

    @Test
    fun `Inv12 - PERP DEX_BUY com 2x aprovado onde 1x reprovaria`() {
        // nocional = 10 × 100 × 1.005 = $1005, reserva $10
        // 1x: req $1015 > $600 → REJEITADO
        // 2x: req $1005 / 2 + $10 = $512.50 < $600 → APROVADO
        val rejected1x = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 1,
        )
        val approved2x = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 2,
        )

        assertThat(rejected1x).isFalse()
        assertThat(approved2x).isTrue()
    }

    @Test
    fun `Inv13 - PERP DEX_SELL com 2x divide nocional por 2`() {
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_SELL,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 2,
        )
        assertThat(ok).isTrue()
    }

    @Test
    fun `Inv14 - SPOT DEX_SELL ignora leverage e usa nocional total`() {
        // SPOT não alavanca. Mesmo passando leverage=2x, exige USDT total.
        // req = $1005 + $10 = $1015 > $600 → REJEITADO mesmo com leverage>1.
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_SELL,
            tradeType          = CexTradeType.SPOT,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 2,
        )
        assertThat(ok).isFalse()
    }

    @Test
    fun `Inv15 - SPOT DEX_BUY ignora leverage e exige saldo fisico do base`() {
        // SPOT DEX_BUY exige saldo físico — leverage não muda isso.
        every { client.getAccountBalance("LINK") } returns BigDecimal.ZERO
        service.refreshBaseBalance("LINK")
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.SPOT,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 5, // ignorado no caminho SPOT físico
        )
        assertThat(ok).isFalse()
    }

    @Test
    fun `Inv16 - leverage zero eh sanitizado para 1x em PERP`() {
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
            leverage           = 0,
        )
        // Sanitizado para 1x → req $1015 > $600 → REJEITADO
        assertThat(ok).isFalse()
    }
}
