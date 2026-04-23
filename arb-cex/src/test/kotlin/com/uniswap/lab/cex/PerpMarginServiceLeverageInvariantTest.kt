package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.TradeDirection
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Invariantes de alavancagem para [PerpMarginService.hasAdequatePerpMargin] (Onda 2 — leverage 2x).
 *
 * Fórmula sob teste:
 *   `required = (tradeSizeBase × cexAsk × bufferMultiplier) / leverage + minCexQuoteReserve`
 *
 * Cobre:
 *  - 1x leverage (baseline pré-Onda 2): margem = nocional × buffer + reserva.
 *  - 2x leverage (Onda 2 default): libera ~50% do USDT exigido em 1x.
 *  - 3x leverage (defesa): divisor escala corretamente além do default.
 *  - leverage <= 0 (defensivo): sanitizado para 1x via `coerceAtLeast(1)`.
 */
class PerpMarginServiceLeverageInvariantTest {

    private fun newService(usdt: BigDecimal): PerpMarginService {
        val client = mockk<CexTradeClient>(relaxed = true)
        every { client.getAccountBalance("USDT") } returns usdt
        every { client.getAccountBalance("ETH")  } returns BigDecimal.ZERO
        val inventory = CexInventoryService(client)
        inventory.refreshBalances()
        return PerpMarginService(inventory)
    }

    @Test
    fun `Inv6 - 1x leverage exige nocional total mais reserva`() {
        // nocional = 10 × 100 = $1000; buffer 1.005 = $1005; + reserva $10 = $1015
        val service = newService(BigDecimal("1100"))
        val ok = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_BUY,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 1,
        )
        assertThat(ok).isTrue()
    }

    @Test
    fun `Inv7 - 1x rejeita quando saldo abaixo do nocional`() {
        val service = newService(BigDecimal("500"))
        val ok = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_BUY,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 1,
        )
        assertThat(ok).isFalse()
    }

    @Test
    fun `Inv8 - 2x leverage libera 50 porcento do USDT exigido`() {
        // Mesmo trade $1000: em 2x, margem = $1005 / 2 + $10 = $512.50
        // Saldo $600 reprovaria em 1x ($1015 req) mas aprova em 2x.
        val service = newService(BigDecimal("600"))

        val rejected1x = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_BUY,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 1,
        )
        val approved2x = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_BUY,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 2,
        )

        assertThat(rejected1x).isFalse()
        assertThat(approved2x).isTrue()
    }

    @Test
    fun `Inv9 - 3x leverage divide nocional por 3 antes de somar reserva`() {
        // nocional × buffer = $1005. Em 3x: $1005 / 3 = $335 + reserva $10 = $345
        val service = newService(BigDecimal("400"))
        val ok = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_SELL,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 3,
        )
        assertThat(ok).isTrue()
    }

    @Test
    fun `Inv10 - leverage zero ou negativo eh sanitizado para 1x`() {
        val service = newService(BigDecimal("500"))
        // leverage=0 deve comportar como 1x → req = $1015 > $500 → REJEITADO
        val ok = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_BUY,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 0,
        )
        assertThat(ok).isFalse()
    }

    @Test
    fun `Inv11 - DEX_SELL Long PERP tambem honra leverage`() {
        // DEX_SELL → Long PERP — mesma fórmula deve aplicar.
        val service = newService(BigDecimal("520"))
        val ok = service.hasAdequatePerpMargin(
            direction          = TradeDirection.DEX_SELL,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("100"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            leverage           = 2,
        )
        assertThat(ok).isTrue()
    }
}
