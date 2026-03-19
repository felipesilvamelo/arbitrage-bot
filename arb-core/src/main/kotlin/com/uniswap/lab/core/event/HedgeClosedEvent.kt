package com.uniswap.lab.core.event

import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.models.CexTradeType
import java.math.BigDecimal

/**
 * Evento publicado pelo HedgedExecutionService após o fechamento completo
 * de uma posição de hedge (ambas as pernas de saída confirmadas).
 *
 * Ouvintes:
 *  - TradeRecordingService: persiste o P&L realizado
 *  - TelegramService: notifica com P&L total (entrada + saída – funding)
 *  - ArbitrageMetrics: acumula P&L realizado de posições fechadas
 *  - TradeEventListener: atualiza cache CEX
 */
data class HedgeClosedEvent(
    val entryId:          HedgeEntryId,
    val pairId:           String,
    val success:          Boolean,
    val error:            String?,
    /** P&L realizado incluindo entrada + saída – funding fees. */
    val realizedPnlUsd:   BigDecimal,
    /** Soma de funding fees pagos durante o ciclo de vida da posição (PERP). */
    val fundingFeesPaid:  BigDecimal,
    val exitDexTxHash:    String?,
    val exitCexOrderId:   String?,
    val exitDexPrice:     BigDecimal? = null,
    val exitCexPrice:     BigDecimal? = null,
    val entryDexPrice:    BigDecimal? = null,
    val entryCexPrice:    BigDecimal? = null,
    val sizeBase:         BigDecimal  = BigDecimal.ZERO,
    val tradeType:        CexTradeType = CexTradeType.SPOT,
    val latencyMs:        Long,
    val dexLatencyMs:     Long?       = null,
    val cexLatencyMs:     Long?       = null,
)
