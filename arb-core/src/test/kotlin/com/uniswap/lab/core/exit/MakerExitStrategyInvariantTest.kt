package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexOrderResult
import com.uniswap.lab.cex.CexOrderStatus
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.domain.models.CexTradeType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Testes invariantes do [MakerExitStrategy].
 *
 * Cobrem todos os fluxos do algoritmo de order-chasing:
 *  1. Seleção correta de preço maker (SELL → ask, BUY → bid)
 *  2. Fill imediato na submissão da ordem
 *  3. Fill via polling
 *  4. Fallback taker quando exchange não suporta Post-Only
 *  5. Fallback taker quando GTX rejection esgota max reprices
 *  6. Fallback taker quando timeout expira
 *  7. Abort de reprice quando cancel falha (proteção contra double fill)
 *  8. Retorno de resultado parcial quando getOrderByClientId falha mas fill já foi confirmado
 *  9. Retorno imediato quando makerExitEnabled = false
 */
class MakerExitStrategyInvariantTest {

    private val cexClient = mockk<CexTradeClient>(relaxed = true)

    /** Book padrão com spread de $1: bid=3000, ask=3001. */
    private val defaultBook = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal("3000"), BigDecimal("1.0"))),
        asks = listOf(BookLevel(BigDecimal("3001"), BigDecimal("1.0"))),
    )

    private val filledResult = CexOrderResult(
        orderId      = "ord-fill-001",
        filled       = true,
        filledSize   = BigDecimal("0.1"),
        filledValue  = BigDecimal("300.1"),
        avgFillPrice = BigDecimal("3001"),
        fee          = BigDecimal("0.06"),
    )

    private val pendingResult = CexOrderResult(
        orderId      = "ord-pending-001",
        filled       = false,
        filledSize   = BigDecimal.ZERO,
        filledValue  = BigDecimal.ZERO,
        avgFillPrice = BigDecimal.ZERO,
        fee          = BigDecimal.ZERO,
    )

    private lateinit var strategy: MakerExitStrategy

    @BeforeEach
    fun setup() {
        strategy = MakerExitStrategy(
            makerExitEnabled    = true,
            makerChaseTimeoutMs = 1_000L,   // timeout curto para testes rápidos
        )
        every { cexClient.getOrderBookDepth(any(), any()) } returns defaultBook
    }

    // ── Invariante 1: Seleção de preço maker ─────────────────────────────────

    /**
     * Inv1-A — SELL maker deve usar best ASK como preço (não bid).
     *
     * Uma ordem SELL ao preço do bid cruzaria o spread → GTX rejeita.
     * A ordem deve ser submetida ao best ask para restar no book como maker.
     */
    @Test
    fun `should_selectAskPrice_when_exitSideIsSell`() {
        assertThat(strategy.selectMakerPrice("SELL", defaultBook))
            .isEqualByComparingTo(BigDecimal("3001")) // best ask
    }

    /**
     * Inv1-B — BUY maker deve usar best BID como preço (não ask).
     *
     * Uma ordem BUY ao preço do ask cruzaria o spread → GTX rejeita.
     * A ordem deve ser submetida ao best bid para restar no book como maker.
     */
    @Test
    fun `should_selectBidPrice_when_exitSideIsBuy`() {
        assertThat(strategy.selectMakerPrice("BUY", defaultBook))
            .isEqualByComparingTo(BigDecimal("3000")) // best bid
    }

    /**
     * Inv1-C — Book vazio retorna null → fallback para taker imediato.
     */
    @Test
    fun `should_returnNull_when_bookIsEmpty`() {
        val emptyBook = OrderBookDepth(bids = emptyList(), asks = emptyList())
        assertThat(strategy.selectMakerPrice("SELL", emptyBook)).isNull()
        assertThat(strategy.selectMakerPrice("BUY", emptyBook)).isNull()
    }

    // ── Invariante 2: Desabilitado por default ────────────────────────────────

    /**
     * Inv2 — Quando makerExitEnabled=false, retorna imediatamente sem chamar a exchange.
     */
    @Test
    fun `should_returnNoMaker_immediately_when_makerExitDisabled`() {
        val disabledStrategy = MakerExitStrategy(makerExitEnabled = false)

        val result = disabledStrategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        assertThat(result.usedMaker).isFalse()
        assertThat(result.result).isNull()
        verify(exactly = 0) { cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any()) }
    }

    // ── Invariante 3: Fill imediato ───────────────────────────────────────────

    /**
     * Inv3 — Ordem maker preenchida imediatamente (filled=true na resposta do post).
     *
     * A exchange pode preencher a ordem maker imediatamente se uma contra-ordem
     * chegar ao mesmo tempo que o post. O resultado deve ser retornado com usedMaker=true.
     */
    @Test
    fun `should_returnFilledMaker_when_orderFilledImmediately`() {
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns filledResult

        val result = strategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        assertThat(result.usedMaker).isTrue()
        assertThat(result.result).isNotNull()
        assertThat(result.result!!.filled).isTrue()
        assertThat(result.result!!.fee).isEqualByComparingTo(BigDecimal("0.06"))
    }

    // ── Invariante 4: Fill via polling ────────────────────────────────────────

    /**
     * Inv4 — Ordem postada no book e preenchida no primeiro ciclo de polling.
     *
     * Simula o fluxo típico de maker: ordem fica no book, depois é matched.
     */
    @Test
    fun `should_returnFilledMaker_when_orderFilledViaPoll`() {
        // 1ª submissão: ordem postada no book (não filled)
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns pendingResult.copy(orderId = "ord-poll-001")

        // Polling: status FILLED na primeira verificação
        every {
            cexClient.getOrder("ord-poll-001", "ETHUSDT")
        } returns CexOrderStatus("ord-poll-001", "FILLED", BigDecimal("0.1"))

        // Busca detalhada com fee
        every {
            cexClient.getOrderByClientId(any(), any())
        } returns filledResult.copy(orderId = "ord-poll-001")

        val result = strategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        assertThat(result.usedMaker).isTrue()
        assertThat(result.result).isNotNull()
        assertThat(result.result!!.filled).isTrue()
    }

    // ── Invariante 5: GTX rejection / sem suporte esgota max reprices ────────

    /**
     * Inv5 — Quando placeLimitPostOnly retorna null (GTX rejection ou exchange sem suporte),
     * o MakerExitStrategy deve incrementar repriceAttempts e tentar no máximo MAX_REPRICE_ATTEMPTS
     * vezes antes de escalar para taker.
     *
     * Semântica de null: "ordem não foi ao book" — seja por GTX (Binance) ou falta de suporte.
     * Após MAX_REPRICE_ATTEMPTS nulls consecutivos → fallback para taker.
     */
    @Test
    fun `should_fallbackToTaker_after_maxReprices_when_placeLimitPostOnlyAlwaysReturnsNull`() {
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns null

        val result = strategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        assertThat(result.usedMaker).isFalse()
        assertThat(result.result).isNull()
        // Deve ter tentado MAX_REPRICE_ATTEMPTS vezes antes de desistir
        verify(exactly = MakerExitStrategy.MAX_REPRICE_ATTEMPTS) {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 7: Cancel falho aborta reprice ─────────────────────────────

    /**
     * Inv7 — Quando cancelOrderWithSymbol retorna false (falha), o reprice é abortado.
     *
     * Proteção contra double fill: se a ordem antiga não for cancelada com sucesso,
     * submeter uma nova ordem poderia resultar em dois fills simultâneos na mesma direção.
     */
    @Test
    fun `should_abortReprice_when_cancelOrderFails`() {
        // Ordem postada com sucesso, fica pendente
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns pendingResult.copy(orderId = "ord-cancel-fail")

        // Polling: order ainda open (não filled, não terminal)
        every {
            cexClient.getOrder("ord-cancel-fail", "ETHUSDT")
        } returns CexOrderStatus("ord-cancel-fail", "NEW", BigDecimal.ZERO)

        // Book se move → trigger reprice
        val movedBook = OrderBookDepth(
            bids = listOf(BookLevel(BigDecimal("3010"), BigDecimal("1.0"))),
            asks = listOf(BookLevel(BigDecimal("3011"), BigDecimal("1.0"))),
        )
        every { cexClient.getOrderBookDepth(any(), any()) } returns movedBook

        // Cancel FALHA
        every { cexClient.cancelOrderWithSymbol("ord-cancel-fail", "ETHUSDT") } returns false

        val result = strategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        // Deve abortar reprice — não submeter segunda ordem
        assertThat(result.usedMaker).isFalse()
        verify(exactly = 1) {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── Invariante 8: Fill confirmado com dados parciais ─────────────────────

    /**
     * Inv8 — Quando getOrder confirma FILLED mas getOrderByClientId falha,
     * deve retornar resultado parcial em vez de silenciar o fill.
     *
     * Previne o bug onde o fill era ignorado e o sistema escalava para taker,
     * resultando em tentativa de fechar uma posição já fechada (reduceOnly error).
     */
    @Test
    fun `should_returnPartialFillResult_when_getOrderByClientIdFails_butOrderIsFilled`() {
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns pendingResult.copy(orderId = "ord-partial-001")

        every {
            cexClient.getOrder("ord-partial-001", "ETHUSDT")
        } returns CexOrderStatus("ord-partial-001", "FILLED", BigDecimal("0.1"))

        // getOrderByClientId falha (timeout, 5xx, etc.)
        every {
            cexClient.getOrderByClientId(any(), any())
        } throws RuntimeException("CEX timeout")

        val result = strategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        // Fill NÃO deve ser silenciado — deve retornar resultado parcial
        assertThat(result.usedMaker).isTrue()
        assertThat(result.result).isNotNull()
        assertThat(result.result!!.filled).isTrue()
        assertThat(result.result!!.filledSize).isEqualByComparingTo(BigDecimal("0.1"))
    }

    // ── Invariante 9: Timeout escala para taker ───────────────────────────────

    /**
     * Inv9 — Quando o timeout expira sem fill, retorna null para o caller escalar para taker.
     *
     * Garante que a posição não fica exposta indefinidamente aguardando um fill maker
     * que pode nunca chegar (mercado unilateral, spread alargado, etc.).
     */
    @Test
    fun `should_fallbackToTaker_and_cancelOrder_when_timeoutExpires`() {
        every {
            cexClient.placeLimitPostOnly(any(), any(), any(), any(), any(), any(), any())
        } returns pendingResult.copy(orderId = "ord-timeout-001")

        // Polling sempre retorna NEW — nunca preenche
        every {
            cexClient.getOrder("ord-timeout-001", "ETHUSDT")
        } returns CexOrderStatus("ord-timeout-001", "NEW", BigDecimal.ZERO)

        // strategy com timeout de 300ms para o teste ser rápido
        val fastStrategy = MakerExitStrategy(
            makerExitEnabled    = true,
            makerChaseTimeoutMs = 300L,
        )

        val result = fastStrategy.attemptMakerExit(
            cexClient       = cexClient,
            productId       = "ETHUSDT",
            exitSide        = "SELL",
            size            = BigDecimal("0.1"),
            book            = defaultBook,
            tradeType       = CexTradeType.PERP,
            reduceOnly      = true,
            cexBaseDecimals = 6,
        )

        assertThat(result.usedMaker).isFalse()
        assertThat(result.result).isNull()
        // Deve ter tentado cancelar a ordem residual
        verify(atLeast = 1) { cexClient.cancelOrderWithSymbol("ord-timeout-001", "ETHUSDT") }
    }
}
