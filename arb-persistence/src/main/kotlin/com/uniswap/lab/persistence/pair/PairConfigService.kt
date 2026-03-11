package com.uniswap.lab.persistence.pair

import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service

/**
 * Implementação de [PairConfigProvider] que lê os pares de arbitragem
 * da tabela `pair_configs` via JPA.
 *
 * Registrada como bean [@Primary] para que [arb-core] e [arb-app] recebam
 * esta implementação ao injetar [PairConfigProvider].
 */
@Primary
@Service
class PairConfigService(
    private val repository: PairConfigJpaRepository,
) : PairConfigProvider {

    private val log = LoggerFactory.getLogger(PairConfigService::class.java)

    override fun activePairs(): List<PairConfig> =
        repository.findAll()
            .filter { it.enabled }
            .map { it.toDomain() }
            .also { log.debug("[PAIR-CONFIG] {} par(es) ativo(s) carregados do banco", it.size) }

    override fun allConfiguredPairs(): List<PairConfig> =
        repository.findAll().map { it.toDomain() }
}
