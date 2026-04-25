package com.uniswap.lab.domain.trade

/**
 * Port que resolve um símbolo bruto da CEX (ex: "ETHUSDT" Binance USDT-M,
 * "ETH-USDT-SWAP" OKX) para o `pairId` interno (ex: "ETH/USDC").
 *
 * Necessário porque o quote asset reportado pela exchange (USDT) frequentemente
 * difere do quote asset do par interno (USDC), inviabilizando comparação por
 * normalização textual. A fonte de verdade é a tabela `pair_cex_configs`,
 * onde o operador declara explicitamente `(exchange_id, product_id) → pair_id`.
 *
 * Implementações devem ser thread-safe e adequadas para chamadas em loops de
 * @Scheduled (cache em memória + invalidação esparsa).
 */
interface CexSymbolResolver {
    /**
     * Resolve `(exchangeId, productId)` → `pairId`.
     * Retorna `null` se não houver mapeamento explícito em `pair_cex_configs`.
     */
    fun resolvePairId(exchangeId: String, productId: String): String?
}
