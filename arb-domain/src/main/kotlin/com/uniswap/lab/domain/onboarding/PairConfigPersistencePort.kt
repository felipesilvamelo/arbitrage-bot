package com.uniswap.lab.domain.onboarding

import com.uniswap.lab.domain.models.PairConfig

/**
 * Port de saída para persistência de [PairConfig].
 *
 * Desacopla o use case de onboarding da implementação JPA concreta,
 * mantendo a camada de Application livre de dependências de infraestrutura.
 */
interface PairConfigPersistencePort {
    /** Persiste um novo [PairConfig] e retorna a entidade salva. */
    fun save(pair: PairConfig): PairConfig
    /** Retorna true se um par com o [id] fornecido já existe no repositório. */
    fun existsById(id: String): Boolean
}
