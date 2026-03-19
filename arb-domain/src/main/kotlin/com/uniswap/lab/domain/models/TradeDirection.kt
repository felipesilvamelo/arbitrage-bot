package com.uniswap.lab.domain.models

import java.math.BigDecimal

/**
 * Direção de trade do ponto de vista da perna DEX.
 *
 * DEX_BUY  — comprar ETH no DEX (USDC → ETH, zeroForOne = false).
 *             No modo hedge: simultaneamente VENDER ETH na CEX.
 *             Sinal de mercado: cexPrice > dexPrice (DEX está barato).
 *
 * DEX_SELL — vender ETH no DEX  (ETH → USDC, zeroForOne = true).
 *             No modo hedge: simultaneamente COMPRAR ETH na CEX.
 *             Sinal de mercado: dexPrice > cexPrice (DEX está caro).
 *
 * Usar este enum em vez de String "BUY"/"SELL" garante exaustividade
 * em when-expressions e elimina strings mágicas nas interfaces de execução.
 */
enum class TradeDirection {
    DEX_BUY,
    DEX_SELL;

    /** Rótulo legado para logs, telemetria e TradeEvent.side (compatível com infra existente). */
    val label: String get() = if (this == DEX_BUY) "BUY" else "SELL"

    /** true quando a perna DEX usa ETH como tokenIn (zeroForOne quando ETH é currency0). */
    val zeroForOne: Boolean get() = this == DEX_SELL

    /**
     * Lado oposto para a perna CEX no modo hedge.
     * DEX_BUY  → CEX "SELL" (vende ETH na CEX para fechar o spread)
     * DEX_SELL → CEX "BUY"  (compra ETH na CEX para fechar o spread)
     */
    val cexSide: String get() = if (this == DEX_BUY) "SELL" else "BUY"

    /**
     * Direção inversa para o fechamento da posição (Exit Engine).
     *
     * Entrada DEX_BUY  (comprou na DEX, vendeu na CEX)
     *   → Saída DEX_SELL (vende na DEX, compra de volta na CEX)
     * Entrada DEX_SELL (vendeu na DEX, comprou na CEX)
     *   → Saída DEX_BUY  (compra na DEX, vende de volta na CEX)
     *
     * Propriedade matemática: inverse(inverse(x)) == x (involução)
     */
    fun inverse(): TradeDirection = when (this) {
        DEX_BUY  -> DEX_SELL
        DEX_SELL -> DEX_BUY
    }

    companion object {
        /**
         * Determina a direção de trade a partir do spread de preços.
         *
         * cexPrice > dexPrice → DEX está barato → comprar no DEX (DEX_BUY)
         * dexPrice ≥ cexPrice → DEX está caro  → vender no DEX (DEX_SELL)
         */
        fun from(cexPrice: BigDecimal, dexPrice: BigDecimal): TradeDirection =
            if (cexPrice > dexPrice) DEX_BUY else DEX_SELL
    }
}
