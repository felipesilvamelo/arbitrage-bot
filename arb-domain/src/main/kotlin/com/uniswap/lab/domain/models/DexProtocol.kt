package com.uniswap.lab.domain.models

/**
 * Protocolo DEX utilizado pela pool de um par de arbitragem.
 *
 * Determina qual adapter de execução e leitura de preço será utilizado
 * pelo [DexAdapterRegistry] para cada par.
 *
 * Cada valor corresponde a um [com.uniswap.lab.core.execution.DexSwapPort] registrado:
 *  - [UNISWAP_V4] → UniswapV4DexAdapter (padrão atual — Base)
 *  - [UNISWAP_V3] → UniswapV3DexAdapter (Base — requer blockchain.uniswap-v3.enabled=true)
 */
enum class DexProtocol {
    UNISWAP_V4,
    UNISWAP_V3,
}
