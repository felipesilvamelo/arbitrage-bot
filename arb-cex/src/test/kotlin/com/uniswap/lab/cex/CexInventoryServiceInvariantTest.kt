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
 * Testes invariantes de Eficiência de Capital para [CexInventoryService.hasAdequateBalance].
 *
 * Invariantes verificadas:
 *  1. SPOT + DEX_BUY → rejeitado sem saldo físico do token base na CEX.
 *  2. PERP + DEX_BUY → APROVADO sem saldo do token base, validando apenas USDT de margem.
 *  3. PERP + DEX_BUY → rejeitado se USDT de margem for insuficiente (1x leverage).
 *  4. SPOT + DEX_SELL → valida USDT para comprar o base token na CEX (comportamento preservado).
 *  5. PERP + DEX_SELL → valida USDT de margem para abrir Long (mesmo comportamento de DEX_SELL).
 */
class CexInventoryServiceInvariantTest {

    private val client  = mockk<CexTradeClient>(relaxed = true)
    private val service = CexInventoryService(client)

    /** Setup padrão: 500 USDT disponíveis, sem saldo de altcoin. */
    @BeforeEach
    fun seedUsdtBalance() {
        every { client.getAccountBalance("USDT") } returns BigDecimal("500")
        every { client.getAccountBalance("ETH")  } returns BigDecimal.ZERO
        service.refreshBalances()
    }

    // ── Invariante 1 ─────────────────────────────────────────────────────────

    /**
     * Invariante 1 — SPOT DEX_BUY: sem saldo de altcoin na CEX, trade é rejeitado.
     *
     * No modo SPOT, fazer o hedge de DEX_BUY significa VENDER o base token na CEX
     * (short spot). Sem o token base disponível, o hedge é impossível.
     */
    @Test
    fun `Inv1 - SPOT DEX_BUY rejeitado sem saldo de altcoin na CEX`() {
        every { client.getAccountBalance("LINK") } returns BigDecimal.ZERO
        service.refreshBaseBalance("LINK")

        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.SPOT,
            tradeSizeBase      = BigDecimal("10"),      // 10 LINK
            cexAsk             = BigDecimal("15"),      // $15/LINK
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal("0.5"),     // 0.5 LINK de reserva mínima
            baseSymbol         = "LINK",
        )

        // required = 10 + 0.5 = 10.5 LINK; disponível = 0 → REJEITADO
        assertThat(ok).isFalse()
    }

    // ── Invariante 2 ─────────────────────────────────────────────────────────

    /**
     * Invariante 2 — PERP DEX_BUY: aprovado SEM saldo de altcoin, validando apenas USDT.
     *
     * Eficiência de Capital: o hedge via Short perpétuo não exige o token base físico.
     * Apenas USDT de margem (1x leverage cross) é necessário.
     */
    @Test
    fun `Inv2 - PERP DEX_BUY aprovado sem saldo de altcoin validando apenas USDT`() {
        // Nenhum saldo de LINK na CEX — cache não inicializado
        // USDT = 500, trade = 10 LINK × $15 = $150 + buffer + reserva

        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),      // 10 LINK
            cexAsk             = BigDecimal("15"),      // $15/LINK
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal("0.5"),     // ignorado no modo PERP
            baseSymbol         = "LINK",
        )

        // required = 10 × 15 × 1.005 + 10 = 160.75 USDT; disponível = 500 → APROVADO
        assertThat(ok).isTrue()
    }

    // ── Invariante 3 ─────────────────────────────────────────────────────────

    /**
     * Invariante 3 — PERP DEX_BUY: rejeitado se USDT de margem for insuficiente.
     *
     * 1x leverage garante que a margem mínima exigida = valor nocional do trade.
     * Evita liquidação por alavancagem excessiva.
     */
    @Test
    fun `Inv3 - PERP DEX_BUY rejeitado se USDT insuficiente para margem`() {
        every { client.getAccountBalance("USDT") } returns BigDecimal("50")
        every { client.getAccountBalance("ETH")  } returns BigDecimal.ZERO
        service.refreshBalances()

        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_BUY,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),      // 10 LINK
            cexAsk             = BigDecimal("15"),      // $15/LINK
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
        )

        // required = 10 × 15 × 1.005 + 10 = 160.75 USDT; disponível = 50 → REJEITADO
        assertThat(ok).isFalse()
    }

    // ── Invariante 4 ─────────────────────────────────────────────────────────

    /**
     * Invariante 4 — SPOT DEX_SELL: comportamento existente preservado.
     *
     * DEX_SELL (vender na DEX, comprar na CEX) sempre valida USDT.
     * Este comportamento não muda entre SPOT e PERP — ambos exigem USDT para comprar/long.
     */
    @Test
    fun `Inv4 - SPOT DEX_SELL aprovado com USDT suficiente`() {
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_SELL,
            tradeType          = CexTradeType.SPOT,
            tradeSizeBase      = BigDecimal("10"),      // 10 LINK
            cexAsk             = BigDecimal("15"),      // $15/LINK
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
        )

        // required = 10 × 15 × 1.005 + 10 = 160.75 USDT; disponível = 500 → APROVADO
        assertThat(ok).isTrue()
    }

    // ── Invariante 5 ─────────────────────────────────────────────────────────

    /**
     * Invariante 5 — PERP DEX_SELL: valida USDT de margem para abrir Long perpétuo.
     *
     * PERP DEX_SELL abre posição Long na CEX — também exige USDT.
     * Comportamento idêntico ao SPOT DEX_SELL para validação de margem.
     */
    @Test
    fun `Inv5 - PERP DEX_SELL aprovado com USDT suficiente para Long`() {
        val ok = service.hasAdequateBalance(
            direction          = TradeDirection.DEX_SELL,
            tradeType          = CexTradeType.PERP,
            tradeSizeBase      = BigDecimal("10"),
            cexAsk             = BigDecimal("15"),
            bufferMultiplier   = BigDecimal("1.005"),
            minCexQuoteReserve = BigDecimal("10"),
            minCexBaseReserve  = BigDecimal.ZERO,
            baseSymbol         = "LINK",
        )

        assertThat(ok).isTrue()
    }
}
