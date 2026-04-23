package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Serviço de validação de margem para contratos perpétuos (PERP).
 *
 * Isolado do [CexInventoryService] para eliminar o acoplamento entre
 * lógica de inventário SPOT (saldo físico de tokens) e a lógica de
 * margem PERP (saldo USDT de colateral).
 *
 * Invariante de Eficiência de Capital PERP:
 * - Contratos perpétuos operam com margem USDT — NUNCA exigem saldo físico do token base.
 * - Tanto DEX_BUY (Short PERP na CEX) quanto DEX_SELL (Long PERP na CEX) requerem
 *   apenas USDT de margem.
 * - A margem requerida escala com `1 / leverage` em modo cross. Para 2x, libera 50%
 *   do USDT que era exigido em 1x.
 *
 * Zero I/O no hot-path — lê apenas o cache volátil de [CexInventoryService].
 */
@Service
class PerpMarginService(
    private val cexInventory: CexInventoryService,
) {
    private val log = LoggerFactory.getLogger(PerpMarginService::class.java)

    /**
     * Valida se o saldo USDT em cache é suficiente para abrir uma posição PERP.
     *
     * Aplicável em ambas as direções:
     *  - [TradeDirection.DEX_BUY] → Short PERP na CEX: exige margem USDT para short.
     *  - [TradeDirection.DEX_SELL] → Long PERP na CEX: exige margem USDT para long.
     *
     * Fórmula:
     *   `required = (tradeSizeBase × cexAsk × bufferMultiplier) / leverage + minCexQuoteReserve`
     *
     * Não verifica saldo físico do token base — essa invariante é exclusiva do SPOT.
     *
     * @param direction          Direção do trade
     * @param tradeSizeBase      Volume em unidades do token base
     * @param cexAsk             Melhor ask do book (para calcular valor nocional em USDT)
     * @param bufferMultiplier   Multiplicador de segurança (ex: 1.005)
     * @param minCexQuoteReserve Reserva mínima de USDT configurada no par
     * @param leverage           Alavancagem cross margin do par (default 1). Divide o nocional
     *                           para obter a margem real exigida pela exchange.
     * @return true se a margem USDT é suficiente para o trade
     */
    fun hasAdequatePerpMargin(
        direction: TradeDirection,
        tradeSizeBase: BigDecimal,
        cexAsk: BigDecimal,
        bufferMultiplier: BigDecimal,
        minCexQuoteReserve: BigDecimal,
        leverage: Int = 1,
    ): Boolean {
        val snap = cexInventory.snapshot() ?: run {
            log.warn("[PERP-MARGIN] Snapshot CEX indisponível — saldo não inicializado.")
            return false
        }
        val safeLeverage = leverage.coerceAtLeast(1).toBigDecimal()
        val required = tradeSizeBase
            .multiply(cexAsk)
            .multiply(bufferMultiplier)
            .divide(safeLeverage, 8, RoundingMode.HALF_UP)
            .add(minCexQuoteReserve)
            .setScale(2, RoundingMode.HALF_UP)

        val ok = snap.usdBalance >= required
        if (!ok) {
            log.warn(
                "[PERP-MARGIN][{}] USDT insuficiente para margem — disponível={} requerido={} leverage={}x",
                direction.label,
                snap.usdBalance.setScale(2, RoundingMode.HALF_UP),
                required,
                leverage,
            )
        }
        return ok
    }
}
