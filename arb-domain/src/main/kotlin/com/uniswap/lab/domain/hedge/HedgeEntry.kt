package com.uniswap.lab.domain.hedge

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.time.Instant

/**
 * Estado do ciclo de vida de uma posição de hedge.
 *
 * Transições válidas:
 *   OPEN → CLOSING  (ExitEngineService.evaluate() via CAS atômico)
 *   CLOSING → CLOSED (closeHedgePosition() após confirmação de ambas as pernas)
 *   OPEN → ORPHAN   (HedgedExecutionService: DEX confirmado, CEX nunca preenchida após retries)
 *   OPEN → CLOSED   (reconciliação de órfão no startup — ignora CLOSING)
 *
 * ORPHAN: posição onde a leg DEX confirmou on-chain mas a leg CEX falhou completamente
 * (esgotou todos os retries). Requer intervenção manual ou reconciliação.
 * O ExitEngineService ignora entradas ORPHAN — não tenta fechar via ordem inversa.
 *
 * A transição OPEN → CLOSING é a trava de idempotência: garante que apenas
 * uma instância do scheduler fecha a posição, mesmo em caso de restart rápido
 * entre o SET CLOSING e a execução das ordens.
 *
 * SHADOW_OPEN: Posição simulada criada pelo Shadow Mode (não real).
 * SHADOW_CLOSED: Posição simulada encerrada (não real).
 */
enum class HedgeStatus { OPEN, CLOSING, CLOSED, ORPHAN, SHADOW_OPEN, SHADOW_CLOSED }

data class HedgeEntry(
    val id: HedgeEntryId,
    val pair: String,
    val clientOrderId: String,
    val cexOrderId: String?,
    val direction: TradeDirection,
    val sizeBase: BigDecimal,
    val filled: Boolean,
    val filledSize: BigDecimal?,
    val avgFillPrice: BigDecimal?,
    val createdAt: Instant,
    val resolvedAt: Instant?,
    /** Exchange CEX onde a ordem foi (ou será) executada. Default "OKX" para retrocompatibilidade. */
    val exchangeId: String = "OKX",
    /**
     * Modelo de execução CEX: [CexTradeType.SPOT] (default) ou [CexTradeType.PERP].
     */
    val tradeType: CexTradeType = CexTradeType.SPOT,
    /**
     * Estado do ciclo de vida da posição.
     */
    val status: HedgeStatus = HedgeStatus.OPEN,
    /**
     * Acumulado de funding fees pagos desde a abertura (apenas PERP).
     */
    val accumulatedFundingFees: BigDecimal? = null,
    /**
     * Preço DEX on-chain confirmado no fechamento da posição.
     */
    val exitDexPrice: BigDecimal? = null,
    /**
     * Preço médio de fill CEX no fechamento (avgFillPrice da ordem de saída).
     */
    val exitCexPrice: BigDecimal? = null,

    // --- Novos campos de Auditoria Financeira (V18) ---
    val entryDexPrice: BigDecimal? = null,
    val entryGasCostUsd: BigDecimal? = null,
    val exitGasCostUsd: BigDecimal? = null,
    val netPnlUsd: BigDecimal? = null,
    // --- Friction Costs: Taker Fees CEX (V21) ---
    /** Corretagem paga na abertura da posição CEX (em USD). */
    val entryCexFeeUsd: BigDecimal? = null,
    /** Corretagem paga no fechamento da posição CEX (em USD). */
    val exitCexFeeUsd: BigDecimal? = null,
) {
    val isPending: Boolean get() = !filled && resolvedAt == null
    val isOpen:    Boolean get() = status == HedgeStatus.OPEN
    val isClosing: Boolean get() = status == HedgeStatus.CLOSING
    val isShadow:  Boolean get() = status == HedgeStatus.SHADOW_OPEN || status == HedgeStatus.SHADOW_CLOSED

    fun resolve(
        cexOrderId:   String,
        filledSize:   BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry = copy(
        cexOrderId   = cexOrderId,
        filled       = true,
        filledSize   = filledSize,
        avgFillPrice = avgFillPrice,
        resolvedAt   = Instant.now(),
        status       = if (status == HedgeStatus.SHADOW_OPEN) HedgeStatus.SHADOW_OPEN else HedgeStatus.OPEN,
    )

    fun markClosing(): HedgeEntry = copy(status = HedgeStatus.CLOSING)

    /** Marca como órfã: leg DEX confirmou on-chain, mas leg CEX esgotou todos os retries sem fill. */
    fun markOrphan(): HedgeEntry = copy(status = HedgeStatus.ORPHAN, resolvedAt = Instant.now())

    fun close(
        exitDexPrice:    BigDecimal,
        exitCexPrice:    BigDecimal,
        exitGasCostUsd:  BigDecimal? = null,
        exitCexFeeUsd:   BigDecimal? = null,
        netPnlUsd:       BigDecimal? = null,
    ): HedgeEntry = copy(
        status         = if (status == HedgeStatus.SHADOW_OPEN) HedgeStatus.SHADOW_CLOSED else HedgeStatus.CLOSED,
        exitDexPrice   = exitDexPrice,
        exitCexPrice   = exitCexPrice,
        exitGasCostUsd = exitGasCostUsd,
        exitCexFeeUsd  = exitCexFeeUsd,
        netPnlUsd      = netPnlUsd,
        resolvedAt     = Instant.now(),
    )

    fun addFundingFee(fee: BigDecimal): HedgeEntry = copy(
        accumulatedFundingFees = (accumulatedFundingFees ?: BigDecimal.ZERO).add(fee),
    )

    fun estimatedExitPnl(exitSpreadUsd: BigDecimal): BigDecimal =
        exitSpreadUsd.subtract(accumulatedFundingFees ?: BigDecimal.ZERO)
}
