package com.uniswap.lab.cex

/**
 * Registro das exchanges CEX ativas e seus respectivos clientes e provedores de order book.
 *
 * Mapeia exchangeId (ex: "OKX", "BINANCE") para um [CexTradeClient] e um provedor
 * de [OrderBookDepth] em memória (WebSocket cache). Não existe exchange "primária" —
 * todas são candidatas iguais para o [BestBookCexRouter].
 *
 * Instanciado pelo [com.uniswap.lab.app.config.PairEngineConfig] com base nas exchanges
 * habilitadas em `arbitrage.exchanges.*`. Apenas exchanges com `enabled=true` no YAML
 * são registradas — exchanges ausentes são transparentemente ignoradas pelo engine.
 *
 * Thread-safe por design: maps são imutáveis após construção.
 */
class CexClientRegistry(
    private val clients:             Map<String, CexTradeClient>,
    private val orderBookProviders:  Map<String, (String) -> OrderBookDepth?>,
) {
    /** IDs das exchanges registradas (habilitadas globalmente). */
    fun enabledExchangeIds(): Set<String> = clients.keys

    /** true se a exchange está registrada e habilitada. Case-insensitive. */
    fun isEnabled(exchangeId: String): Boolean = clients.containsKey(exchangeId.uppercase())

    /**
     * Retorna o cliente de trading para a exchange, ou null se não registrada.
     * Case-insensitive.
     */
    fun getClient(exchangeId: String): CexTradeClient? = clients[exchangeId.uppercase()]

    /**
     * Retorna o order book em cache para o [productId] da exchange.
     * Pode retornar null se o feed estiver offline ou o cache estiver stale.
     * Case-insensitive para exchangeId.
     */
    fun getBook(exchangeId: String, productId: String): OrderBookDepth? =
        orderBookProviders[exchangeId.uppercase()]?.invoke(productId)
}
