package com.uniswap.lab.core.config

import com.uniswap.lab.domain.models.PairConfig

/**
 * Abstração para leitura da configuração de pares de arbitragem.
 *
 * Permite que [arb-core] consuma a lista de pares sem depender de [arb-persistence],
 * evitando dependência circular. A implementação concreta ([PairConfigService]) vive
 * em [arb-persistence] e é registrada como bean [org.springframework.context.annotation.Primary].
 */
interface PairConfigProvider {

    /** Pares com `enabled = true` — prontos para executar engines. */
    fun activePairs(): List<PairConfig>

    /** Todos os pares configurados (incluindo desabilitados) — usado para aprovações no startup. */
    fun allConfiguredPairs(): List<PairConfig>
}
