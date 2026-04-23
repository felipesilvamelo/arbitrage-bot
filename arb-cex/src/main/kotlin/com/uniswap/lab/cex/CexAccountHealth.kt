package com.uniswap.lab.cex

import java.math.BigDecimal
import java.time.Instant

/**
 * Snapshot da saúde da conta CEX em um instante específico.
 *
 * Usado para observabilidade de margem em estratégias com leverage > 1x:
 *  - Bloquear nova entrada quando `marginRatio` cai abaixo de threshold (Onda 2.2).
 *  - Acionar kill-switch emergencial quando `marginRatio` cai abaixo de threshold crítico (Onda 2.3).
 *  - Exportar gauges Prometheus (Onda 2.4).
 *  - Disparar alertas Telegram (Onda 2.5).
 *
 * Campos opcionais (`null`) indicam que a exchange não expõe a métrica ou houve erro
 * parcial na consulta. Consumidores devem fail-closed quando o valor for `null`.
 *
 * @property exchangeId         Identificador da exchange (ex: "OKX", "BINANCE").
 * @property accountEquityUsd   Patrimônio líquido em USD (margem disponível + PnL não realizado).
 * @property maintenanceMarginUsd Margem de manutenção total agregada em USD.
 * @property marginRatio        Ratio livre = freeMargin / equity. 1.0 = nada usado, 0.0 = liquidação iminente.
 * @property unrealizedPnlUsd   PnL não realizado em USD (PERP). Pode ser negativo.
 * @property timestamp          Quando este snapshot foi obtido.
 */
data class CexAccountHealth(
    val exchangeId:           String,
    val accountEquityUsd:     BigDecimal,
    val maintenanceMarginUsd: BigDecimal,
    val marginRatio:          BigDecimal,
    val unrealizedPnlUsd:     BigDecimal,
    val timestamp:            Instant = Instant.now(),
)
