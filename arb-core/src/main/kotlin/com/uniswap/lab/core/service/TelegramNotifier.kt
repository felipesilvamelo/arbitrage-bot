package com.uniswap.lab.core.service

import java.math.BigDecimal

interface TelegramNotifier {
    fun sendTradeNotification(
        side: String,
        amount: BigDecimal,
        deltaUsd: BigDecimal,
        totalUsd: BigDecimal,
        txHash: String,
        gainPct: BigDecimal? = null,
        dexUsd: BigDecimal = BigDecimal.ZERO,  // valor total da perna DEX (base + USDC)
        cexUsd: BigDecimal = BigDecimal.ZERO,  // valor total da perna CEX
    )

    /**
     * Envia alerta operacional genérico (warning ou critical).
     *
     * Usado por listeners de risco como [com.uniswap.lab.core.risk.MarginAlertListener]
     * para reportar margem CEX baixa ou crítica (Onda 2 — leverage 2x).
     *
     * Implementação default no-op preserva compatibilidade com testes que usam mocks
     * sem implementar este método.
     *
     * @param severity "WARNING" (margem baixa) ou "CRITICAL" (próximo de liquidação)
     * @param title    Linha de cabeçalho curta (ex: "Margem CEX baixa: OKX")
     * @param body     Corpo livre da mensagem (HTML simples permitido)
     */
    fun sendOperationalAlert(severity: String, title: String, body: String) {}
}
