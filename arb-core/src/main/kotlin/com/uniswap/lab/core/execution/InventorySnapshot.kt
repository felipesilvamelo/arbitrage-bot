package com.uniswap.lab.core.execution

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Snapshot imutável do inventário da carteira em um instante de tempo.
 *
 * Passado ao [ExecutionService] para que o Delta Real pós-trade seja calculado
 * sem chamadas RPC adicionais no hot-path.
 */
data class InventorySnapshot(
    val ethBalance:  BigDecimal,
    val usdcBalance: BigDecimal,
    val cexPrice:    BigDecimal,
) {
    /** Patrimônio total normalizado em ETH = ETH + USDC / cexPrice. */
    val totalEth: BigDecimal by lazy {
        if (cexPrice > BigDecimal.ZERO)
            ethBalance.add(usdcBalance.divide(cexPrice, 8, RoundingMode.HALF_UP))
                .setScale(8, RoundingMode.HALF_UP)
        else ethBalance
    }
}
