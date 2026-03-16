package com.uniswap.lab.core.execution

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Snapshot imutável do inventário da carteira em um instante de tempo.
 *
 * Passado ao [ExecutionService] para que o Delta Real pós-trade seja calculado
 * sem chamadas RPC adicionais no hot-path.
 *
 * [baseBalance] representa o saldo do token base do par — pode ser ETH, LINK, UNI, cbETH, etc.
 */
data class InventorySnapshot(
    val baseBalance: BigDecimal,
    val usdcBalance: BigDecimal,
    val cexPrice:    BigDecimal,
) {
    /** Patrimônio total normalizado em unidades do token base = base + USDC / cexPrice. */
    val totalBase: BigDecimal by lazy {
        if (cexPrice > BigDecimal.ZERO)
            baseBalance.add(usdcBalance.divide(cexPrice, 8, RoundingMode.HALF_UP))
                .setScale(8, RoundingMode.HALF_UP)
        else baseBalance
    }
}
