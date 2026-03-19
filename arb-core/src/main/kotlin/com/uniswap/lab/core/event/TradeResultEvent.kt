package com.uniswap.lab.core.event

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal

/**
 * Evento de domínio publicado por [com.uniswap.lab.core.execution.HedgedExecutionService]
 * ao final de cada ciclo de hedge (sucesso, split fill ou falha).
 *
 * Carrega todas as métricas, dados de P&L e flags de alerta necessários para que
 * ouvintes assíncronos ([TradeRecorder], [ArbitrageMetrics], [TelegramNotifier],
 * [RebalanceService]) processem os resultados sem bloquear o hot-path de execução.
 */
enum class TradeStatus { SUCCESS, SPLIT_FILL, FAILED }

data class TradeResultEvent(
    /** Resultado do ciclo de hedge. */
    val status:          TradeStatus,
    val pairId:          String,
    val direction:       TradeDirection,
    /** Hash da transação DEX confirmada on-chain (null em caso de falha pré-DEX). */
    val dexTxHash:       String?,
    /** ID da ordem CEX preenchida (null em FAILED ou se CEX nunca chegou a ser chamada). */
    val cexOrderId:      String?,
    /** Volume em unidades do token base (ex: ETH, LINK). */
    val sizeBase:        BigDecimal,
    /** Volume em USD estimado no momento do trade. */
    val sizeUsd:         BigDecimal,
    /** Preço de execução DEX confirmado on-chain. */
    val dexPrice:        BigDecimal,
    /** Preço de fill médio da CEX (avgFillPrice). */
    val cexPrice:        BigDecimal,
    /** Custo de gas em USD (ETH × gasPriceGwei × gasEstimate). */
    val gasCostUsd:      BigDecimal,
    /** Fee cobrada pela CEX na ordem. */
    val cexFeeUsd:       BigDecimal,
    /** Fee cobrada pelo pool Uniswap V4. */
    val poolFeeUsd:      BigDecimal,
    /** Lucro líquido do ciclo: receita − custo − gas − fees. */
    val netProfitUsd:    BigDecimal,
    /** Latência total do ciclo DEX+CEX em ms. */
    val latencyMs:       Long,
    /** true se detectSelfArbitrage retornou divergência > 2% pós-trade. */
    val selfArbDetected: Boolean = false,
    /** true se todos os [CEX_RETRY_COUNT] retries foram esgotados sem fill (split fill). */
    val cexExhausted:    Boolean = false,
    /** Latência da leg DEX: tempo entre início do broadcast e confirmação on-chain (null em FAILED). */
    val dexLatencyMs:    Long?   = null,
    /** Latência da leg CEX: tempo entre envio da primeira ordem e confirmação do fill (null em FAILED). */
    val cexLatencyMs:    Long?   = null,
    /** Funding rate no momento da decisão (null para trades SPOT ou quando feed indisponível). */
    val fundingRatePct:  BigDecimal? = null,
    /** Custo estimado de funding incorporado ao dynamicFloor (ZERO para SPOT ou taxa favorável). */
    val fundingCostUsd:  BigDecimal  = BigDecimal.ZERO,
    /**
     * Modelo de execução CEX: SPOT (default) ou PERP.
     * FIX V15: adicionado para rastreabilidade de P&L por modalidade.
     */
    val tradeType:       CexTradeType = CexTradeType.SPOT,
)
