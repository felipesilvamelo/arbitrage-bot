package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.dex.DexSwapPort
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Registro central de adapters DEX.
 *
 * Recebe todos os beans que implementam [DexSwapPort] e roteia cada par
 * para o adapter correto com base em [PairConfig.dexProtocol].
 *
 * Novos protocolos (ex: Aerodrome) são suportados automaticamente ao
 * adicionar um bean que implemente [DexSwapPort] — zero mudança aqui.
 *
 * Falha rápida: se um par referencia um protocolo sem adapter registrado
 * (ex: V3 com uniswap-v3.enabled=false), lança [IllegalStateException]
 * com mensagem clara antes de qualquer execução.
 */
@Service
class DexAdapterRegistry(adapters: List<DexSwapPort>) {

    private val log = LoggerFactory.getLogger(DexAdapterRegistry::class.java)
    private val registry: Map<DexProtocol, DexSwapPort> = adapters.associateBy { it.protocol }

    init {
        log.info("[DEX] Adapters registrados: {}", registry.keys)
    }

    /**
     * Retorna o adapter DEX correspondente ao protocolo do par.
     *
     * @throws IllegalStateException se o protocolo não tiver adapter registrado.
     *   Causas comuns: uniswap-v3.enabled=false mas par usa UNISWAP_V3.
     */
    fun forPair(pair: PairConfig): DexSwapPort =
        registry[pair.dexProtocol]
            ?: throw IllegalStateException(
                "Protocolo DEX '${pair.dexProtocol}' não possui adapter registrado para o par '${pair.id}'. " +
                "Adapters ativos: ${registry.keys}. " +
                "Para UNISWAP_V3: defina blockchain.uniswap-v3.enabled=true no application.yml."
            )

    /** Retorna os protocolos com adapters ativos — usado no startup para logging e validação. */
    fun activeProtocols(): Set<DexProtocol> = registry.keys
}
