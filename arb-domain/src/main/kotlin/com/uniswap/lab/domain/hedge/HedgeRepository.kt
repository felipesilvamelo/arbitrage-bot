package com.uniswap.lab.domain.hedge

import java.math.BigDecimal

interface HedgeRepository {
    fun save(entry: HedgeEntry): HedgeEntry
    fun findPending(): List<HedgeEntry>
    fun findByClientOrderId(clientOrderId: String): HedgeEntry?
    fun markResolved(
        id: HedgeEntryId,
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry?
    fun deleteById(id: HedgeEntryId)

    /** Busca todas as posições com status OPEN. Usado pelo ExitEngineService a cada 5s. */
    fun findAllOpen(): List<HedgeEntry>

    /**
     * CAS atômico OPEN → CLOSING.
     * @return true se a transição ocorreu (este worker "ganhou" o lock)
     *         false se a posição já estava em CLOSING ou CLOSED
     */
    fun compareAndSetClosing(id: HedgeEntryId): Boolean

    /** Marca a posição como CLOSED com os preços reais de execução. */
    fun markClosed(
        id: HedgeEntryId,
        exitDexPrice: BigDecimal,
        exitCexPrice: BigDecimal,
    ): HedgeEntry?

    /**
     * Adiciona funding fee ao acumulado da posição.
     * @return novo acumulado após adição, ou null se a entrada não existe
     */
    fun addFundingFee(id: HedgeEntryId, fee: BigDecimal): BigDecimal?
}
