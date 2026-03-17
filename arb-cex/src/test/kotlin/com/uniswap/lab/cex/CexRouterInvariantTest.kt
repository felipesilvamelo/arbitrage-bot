package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.TradeDirection
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Testes invariantes do [BestBookCexRouter].
 *
 * Invariantes verificadas:
 *  1. DEX_SELL → escolhe candidato com maior bestBid (maximiza receita)
 *  2. DEX_BUY  → escolhe candidato com menor bestAsk (minimiza custo)
 *  3. Router usa book real — nunca mid-price
 *  4. Lista vazia retorna null (sem crash)
 *  5. Candidato com bestAsk = 0 é excluído do ranking DEX_BUY
 *  6. Lista com único candidato retorna esse candidato (sem fallback para outra exchange)
 *  7. Lista com único candidato inválido (ask=0) retorna null para DEX_BUY
 */
class CexRouterInvariantTest {

    private val router = BestBookCexRouter()

    private fun book(bid: String, ask: String) = OrderBookDepth(
        bids = listOf(BookLevel(BigDecimal(bid), BigDecimal("10"))),
        asks = listOf(BookLevel(BigDecimal(ask), BigDecimal("10"))),
    )

    private fun candidate(bid: String, ask: String): CexRouter.CexCandidate =
        CexRouter.CexCandidate(
            client    = mockk<CexTradeClient>(relaxed = true),
            productId = "FAKE",
            orderBook = book(bid, ask),
        )

    // ── Invariante 1 ─────────────────────────────────────────────────────────

    /**
     * Invariante 1 — DEX_SELL: seleciona exchange com maior bid.
     *
     * Binance bid=8.50 > OKX bid=8.30 → deve selecionar Binance.
     * Decisão baseada no book real, não no mid-price.
     */
    @Test
    fun `DEX_SELL seleciona candidato com maior bestBid`() {
        val okx     = candidate(bid = "8.30", ask = "8.35")
        val binance = candidate(bid = "8.50", ask = "8.55")

        val winner = router.selectBest(TradeDirection.DEX_SELL, listOf(okx, binance))

        assertThat(winner).isNotNull
        assertThat(winner!!.orderBook.bestBid)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isEqualTo(BigDecimal("8.50"))
    }

    // ── Invariante 2 ─────────────────────────────────────────────────────────

    /**
     * Invariante 2 — DEX_BUY: seleciona exchange com menor ask.
     *
     * OKX ask=8.30 < Binance ask=8.50 → deve selecionar OKX.
     */
    @Test
    fun `DEX_BUY seleciona candidato com menor bestAsk`() {
        val okx     = candidate(bid = "8.20", ask = "8.30")
        val binance = candidate(bid = "8.40", ask = "8.50")

        val winner = router.selectBest(TradeDirection.DEX_BUY, listOf(okx, binance))

        assertThat(winner).isNotNull
        assertThat(winner!!.orderBook.bestAsk)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isEqualTo(BigDecimal("8.30"))
    }

    // ── Invariante 3 ─────────────────────────────────────────────────────────

    /**
     * Invariante 3 — router usa book real, nunca mid-price.
     *
     * OKX: bid=8.00, ask=8.60 → mid=8.30 (aparentemente melhor)
     * Binance: bid=8.50, ask=8.55 → mid=8.525
     *
     * Para DEX_SELL (vendemos na CEX), bid é o que importa → Binance (8.50 > 8.00).
     * Se o router usasse mid-price escolheria Binance de qualquer forma, mas aqui
     * mudamos o cenário para que mid-price e bid apontem para exchanges diferentes.
     *
     * OKX: bid=8.00, ask=9.00  → mid=8.50
     * Binance: bid=8.40, ask=8.50 → mid=8.45
     * Mid-price favorece OKX (8.50), mas bid favorece Binance (8.40 > 8.00).
     * Um router correto deve escolher Binance para DEX_SELL.
     */
    @Test
    fun `DEX_SELL usa bid real nao mid-price`() {
        val okxMidLooksGood     = candidate(bid = "8.00", ask = "9.00")   // mid=8.50, bid=8.00
        val binanceBidIsBetter  = candidate(bid = "8.40", ask = "8.50")   // mid=8.45, bid=8.40

        val winner = router.selectBest(TradeDirection.DEX_SELL, listOf(okxMidLooksGood, binanceBidIsBetter))

        // Bid: Binance 8.40 > OKX 8.00 → router deve escolher Binance
        assertThat(winner!!.orderBook.bestBid)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isEqualTo(BigDecimal("8.40"))
    }

    // ── Invariante 4 ─────────────────────────────────────────────────────────

    /**
     * Invariante 4 — lista vazia retorna null sem lançar exceção.
     */
    @Test
    fun `lista vazia retorna null para qualquer direcao`() {
        assertThat(router.selectBest(TradeDirection.DEX_SELL, emptyList())).isNull()
        assertThat(router.selectBest(TradeDirection.DEX_BUY,  emptyList())).isNull()
    }

    // ── Invariante 5 ─────────────────────────────────────────────────────────

    /**
     * Invariante 5 — candidato com bestAsk = 0 é excluído do ranking DEX_BUY.
     *
     * Um ask de 0 indica book inválido/vazio. O router não deve selecionar este candidato
     * mesmo que seja o único na lista.
     */
    @Test
    fun `DEX_BUY exclui candidato com bestAsk zero`() {
        val invalidBook = CexRouter.CexCandidate(
            client    = mockk<CexTradeClient>(relaxed = true),
            productId = "FAKE",
            orderBook = OrderBookDepth(emptyList(), emptyList()),  // bestAsk = 0
        )

        val winner = router.selectBest(TradeDirection.DEX_BUY, listOf(invalidBook))

        assertThat(winner).isNull()
    }

    // ── Invariante 6 ─────────────────────────────────────────────────────────

    /**
     * Invariante 6 — lista com único candidato retorna esse candidato sem fallback.
     *
     * Garante que o modelo genérico (sem exchange "primária") funciona com apenas
     * uma exchange ativa: o bot opera normalmente sem precisar de uma segunda exchange.
     */
    @Test
    fun `lista com unico candidato retorna esse candidato para DEX_SELL`() {
        val only = candidate(bid = "7.00", ask = "7.10")

        val winner = router.selectBest(TradeDirection.DEX_SELL, listOf(only))

        assertThat(winner).isNotNull
        assertThat(winner!!.orderBook.bestBid)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isEqualTo(BigDecimal("7.00"))
    }

    @Test
    fun `lista com unico candidato retorna esse candidato para DEX_BUY`() {
        val only = candidate(bid = "7.00", ask = "7.10")

        val winner = router.selectBest(TradeDirection.DEX_BUY, listOf(only))

        assertThat(winner).isNotNull
        assertThat(winner!!.orderBook.bestAsk)
            .usingComparator(Comparator { a, b -> a.compareTo(b) })
            .isEqualTo(BigDecimal("7.10"))
    }

    // ── Invariante 7 ─────────────────────────────────────────────────────────

    /**
     * Invariante 7 — único candidato com book inválido retorna null, não lança exceção.
     *
     * Garante que o engine não crasheia quando o único book disponível está stale/vazio.
     * O [PairEngineConfig] deve garantir ao menos uma exchange ativa no startup,
     * mas o router deve ser defensivo em runtime.
     */
    @Test
    fun `unico candidato invalido retorna null sem lancar excecao`() {
        val invalidBook = CexRouter.CexCandidate(
            client    = mockk<CexTradeClient>(relaxed = true),
            productId = "FAKE",
            orderBook = OrderBookDepth(emptyList(), emptyList()),  // bestBid = 0, bestAsk = 0
        )

        // DEX_SELL: bestBid = 0, mas maxByOrNull ainda retorna esse único candidato
        // (router não filtra DEX_SELL com bid=0 — engine já faz essa verificação antes de chamar router)
        val sellWinner = router.selectBest(TradeDirection.DEX_SELL, listOf(invalidBook))
        assertThat(sellWinner).isNotNull  // router não filtra DEX_SELL por bid

        // DEX_BUY: bestAsk = 0 → explicitamente excluído (Invariante 5)
        val buyWinner = router.selectBest(TradeDirection.DEX_BUY, listOf(invalidBook))
        assertThat(buyWinner).isNull()
    }
}
