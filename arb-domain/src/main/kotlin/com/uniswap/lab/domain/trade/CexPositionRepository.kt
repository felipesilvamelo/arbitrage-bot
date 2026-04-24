package com.uniswap.lab.domain.trade

import com.uniswap.lab.domain.models.CexPositionRisk

/**
 * Porta de persistência do estado atual de posições CEX abertas (camada 1 de
 * auditoria — espelho do que a exchange reporta).
 *
 * Para trilha temporal, ver `PerpPositionSnapshotRepository`.
 */
interface CexPositionRepository {

    /**
     * Reconcilia atomicamente o estado de uma exchange com o snapshot recebido:
     *   - faz upsert de todas as [positions];
     *   - remove linhas cujo `symbol` não está mais presente em [positions].
     *
     * Operação única em transação para evitar janela onde a tabela aparece vazia.
     *
     * O chamador é responsável pelo circuit breaker anti-wipe — se [positions]
     * vier vazio por falha transitória, NÃO chame este método (caso contrário
     * a tabela será esvaziada para a exchange).
     */
    fun reconcile(exchangeId: String, positions: List<CexPositionRisk>)

    /** Busca todas as posições abertas (usado pelo PerpPositionMonitoringService). */
    fun findAll(): List<CexPositionRisk>

    /** Busca posições abertas de uma exchange específica. */
    fun findByExchange(exchangeId: String): List<CexPositionRisk>
}
