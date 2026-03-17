package com.uniswap.lab.persistence.pair

import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service
import java.math.BigDecimal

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

    /**
     * Atualiza pontualmente o [PairConfig.selfArbThresholdPct] de um par na base de dados.
     * Utilizado pelo [com.uniswap.lab.app.startup.ThresholdCalibrationRunner] no startup
     * para gravar o threshold calculado automaticamente via livro de ordens real da CEX.
     *
     * Não recarrega o cache em memória — os engines lêem o valor na próxima inicialização
     * ou quando o PairConfigProvider for consultado novamente.
     */
    fun updateSelfArbThreshold(pairId: String, threshold: BigDecimal) {
        repository.updateSelfArbThreshold(pairId, threshold)
        log.debug("[PAIR-CONFIG] {} selfArbThresholdPct atualizado para {}", pairId, threshold)
    }
}
