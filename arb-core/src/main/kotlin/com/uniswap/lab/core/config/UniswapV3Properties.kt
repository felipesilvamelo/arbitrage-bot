package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Propriedades de configuração do adapter Uniswap V3 para a rede Base.
 *
 * Binding via `@ConfigurationProperties("blockchain.uniswap-v3")`.
 * O bean [com.uniswap.lab.core.execution.UniswapV3DexAdapter] só é criado
 * quando [enabled] = true (ver @ConditionalOnProperty no BlockchainConfig).
 *
 * Endereços padrão = contratos oficiais implantados na rede Base (chainId 8453).
 * Substitua via variáveis de ambiente se necessário para testes em fork local.
 */
@ConfigurationProperties(prefix = "blockchain.uniswap-v3")
data class UniswapV3Properties(
    /**
     * Toggle global de ativação do protocolo V3.
     *
     * false (padrão) → bean UniswapV3DexAdapter NÃO é criado, zero overhead.
     * true           → adapter V3 ativo; pares com dex_protocol='UNISWAP_V3' podem ser habilitados.
     *
     * Um par com dex_protocol='UNISWAP_V3' e enabled=true mas este flag=false
     * causa falha de startup com mensagem clara (fail-fast intencional).
     */
    val enabled: Boolean = false,

    /**
     * Endereço do SwapRouter02 (Uniswap V3) na rede Base.
     * Padrão: contrato oficial Uniswap V3 SwapRouter02 na Base (chainId 8453).
     */
    val routerAddress: String = "0x2626664c2603336E57B271c5C0b26F421741e481",

    /**
     * Endereço da UniswapV3Factory na rede Base.
     * Usado para descobrir o endereço de uma pool dado tokenA, tokenB e fee tier.
     * Padrão: contrato oficial Uniswap V3 Factory na Base (chainId 8453).
     */
    val factoryAddress: String = "0x33128a8fC17869897dcE68Ed026d694621f6FDfD",
)
