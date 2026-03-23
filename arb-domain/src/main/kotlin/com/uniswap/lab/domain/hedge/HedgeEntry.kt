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
 */
enum class HedgeStatus { OPEN, CLOSING, CLOSED, ORPHAN }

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
     * Modelo de execução CEX: SPOT (default) ou PERP.
     *
     * CRÍTICO para HedgeReconciliationService: o rollback de uma posição PERP
     * requer uma ordem de fechamento com posSide oposto (OKX SWAP), não uma
     * ordem nova SPOT. Sem este campo, o rollback abre nova posição em vez de fechar.
     */
    val tradeType: CexTradeType = CexTradeType.SPOT,
    /**
     * Estado do ciclo de vida da posição.
     * Máquina de estados: OPEN → CLOSING → CLOSED.
     * CLOSING é o "compare-and-set" que garante idempotência no ExitEngineService.
     */
    val status: HedgeStatus = HedgeStatus.OPEN,
    /**
     * Acumulado de funding fees pagos desde a abertura (apenas PERP).
     * Descontado no estimatedExitPnl pelo ExitEngineService.
     * null = sem pagamentos registrados ou posição SPOT.
     */
    val accumulatedFundingFees: BigDecimal? = null,
    /**
     * Preço DEX on-chain confirmado no fechamento da posição.
     * null enquanto a posição estiver OPEN ou CLOSING.
     */
    val exitDexPrice: BigDecimal? = null,
    /**
     * Preço médio de fill CEX no fechamento (avgFillPrice da ordem de saída).
     * null enquanto a posição estiver OPEN ou CLOSING.
     */
    val exitCexPrice: BigDecimal? = null,
) {
    val isPending: Boolean get() = !filled && resolvedAt == null
    val isOpen: Boolean get() = status == HedgeStatus.OPEN
    val isClosing: Boolean get() = status == HedgeStatus.CLOSING

    fun resolve(
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry = copy(
        cexOrderId   = cexOrderId,
        filled       = true,
        filledSize   = filledSize,
        avgFillPrice = avgFillPrice,
        resolvedAt   = Instant.now(),
        status       = HedgeStatus.OPEN,
    )

    fun markClosing(): HedgeEntry = copy(status = HedgeStatus.CLOSING)

    /** Marca como órfã: leg DEX confirmou on-chain, mas leg CEX esgotou todos os retries sem fill. */
    fun markOrphan(): HedgeEntry = copy(status = HedgeStatus.ORPHAN, resolvedAt = Instant.now())

    fun close(
        exitDexPrice: BigDecimal,
        exitCexPrice: BigDecimal,
    ): HedgeEntry = copy(
        status       = HedgeStatus.CLOSED,
        exitDexPrice = exitDexPrice,
        exitCexPrice = exitCexPrice,
        resolvedAt   = Instant.now(),
    )

    fun addFundingFee(fee: BigDecimal): HedgeEntry = copy(
        accumulatedFundingFees = (accumulatedFundingFees ?: BigDecimal.ZERO).add(fee),
    )

    fun estimatedExitPnl(exitSpreadUsd: BigDecimal): BigDecimal =
        exitSpreadUsd.subtract(accumulatedFundingFees ?: BigDecimal.ZERO)
}
