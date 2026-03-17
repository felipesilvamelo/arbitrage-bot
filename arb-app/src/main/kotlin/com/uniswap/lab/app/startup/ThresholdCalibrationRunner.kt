package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.persistence.pair.PairConfigService
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Calibra dinamicamente o [PairConfig.selfArbThresholdPct] de cada par ativo
 * no startup da aplicação, quando o valor ainda não foi configurado manualmente.
 *
 * ## Algoritmo
 * Para cada par ativo com `selfArbThresholdPct == null`:
 * 1. Consulta o livro de ordens da CEX (20 níveis)
 * 2. Converte `tradeSizeUsd` → `tradeSizeBase` usando o `bestAsk`
 * 3. Calcula o `naturalSpread` = `(bestAsk - bestBid) / bestAsk`
 * 4. Calcula o VWAP agredindo os Asks para a quantidade `tradeSizeBase`
 * 5. `expectedSlippage` = `(vwap - bestAsk) / bestAsk`
 * 6. `optimalThreshold` = `expectedSlippage + naturalSpread + 0.005` (ruído fixo 0.5%)
 * 7. Aplica floor de [THRESHOLD_FLOOR] para evitar valores irrealistas em pares super-líquidos
 * 8. Grava o resultado na base de dados
 *
 * ## Fallbacks
 * - `tradeSizeUsd == null` (par com sizing dinâmico): grava [FALLBACK_THRESHOLD] + WARN
 * - Livro com liquidez insuficiente para calcular VWAP: grava [FALLBACK_THRESHOLD] + WARN
 * - Qualquer exceção de I/O da CEX: grava [FALLBACK_THRESHOLD] + WARN, não bloqueia o startup
 *
 * ## Ordem de execução
 * - @Order(1): [com.uniswap.lab.core.startup.StartupHealthCheck] — valida CEX API, RPC, wallet
 * - @Order(2): [ThresholdCalibrationRunner] — calibra thresholds com liquidez real
 * - @Order(3): [StartupEquityRunner] — snapshot de equity
 */
@Component
@Order(2)
class ThresholdCalibrationRunner(
    private val pairConfigProvider: PairConfigProvider,
    private val pairConfigService: PairConfigService,
    private val cexTradeClient: CexTradeClient,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(ThresholdCalibrationRunner::class.java)

    companion object {
        /** 0.5% — ruído de mercado adicionado ao threshold calculado */
        private val NOISE_FLOOR = BigDecimal("0.005")

        /** 0.5% — threshold mínimo absoluto, evita valores irrealistas em pares super-líquidos */
        private val THRESHOLD_FLOOR = BigDecimal("0.005")

        /** 2% — threshold conservador usado como fallback quando a calibração não é possível */
        private val FALLBACK_THRESHOLD = BigDecimal("0.02")

        private const val ORDER_BOOK_LEVELS = 20
    }

    override fun run(args: ApplicationArguments) {
        val pairs = pairConfigProvider.activePairs()
        log.info("[AUTO-TUNING] Iniciando calibração de threshold para {} par(es) ativo(s).", pairs.size)

        for (pair in pairs) {
            if (pair.selfArbThresholdPct != null) {
                log.info(
                    "[AUTO-TUNING] {} — threshold manual ({}) respeitado, calibração ignorada.",
                    pair.id, pair.selfArbThresholdPct,
                )
                continue
            }
            calibrate(pair)
        }
    }

    private fun calibrate(pair: PairConfig) {
        try {
            val book    = cexTradeClient.getOrderBookDepth(pair.cexTradingProductId, ORDER_BOOK_LEVELS)
            val bestBid = book.bestBid
            val bestAsk = book.bestAsk

            if (bestAsk <= BigDecimal.ZERO || bestBid <= BigDecimal.ZERO) {
                log.warn(
                    "[AUTO-TUNING] {} — book vazio (bid={}, ask={}). Usando fallback {}%.",
                    pair.id, bestBid, bestAsk, FALLBACK_THRESHOLD,
                )
                pairConfigService.updateSelfArbThreshold(pair.id, FALLBACK_THRESHOLD)
                return
            }

            val tradeSizeUsd = pair.tradeSizeUsd
            if (tradeSizeUsd == null) {
                log.warn(
                    "[AUTO-TUNING] {} — tradeSizeUsd não definido (par usa sizing dinâmico). " +
                    "Impossível calcular VWAP sem tamanho fixo. Usando fallback {}%.",
                    pair.id, FALLBACK_THRESHOLD,
                )
                pairConfigService.updateSelfArbThreshold(pair.id, FALLBACK_THRESHOLD)
                return
            }

            val tradeSizeBase = tradeSizeUsd.divide(bestAsk, 8, RoundingMode.HALF_UP)
            val naturalSpread = (bestAsk - bestBid).divide(bestAsk, 8, RoundingMode.HALF_UP)

            val vwap = computeVwap(book.asks, tradeSizeBase)
            if (vwap == null) {
                log.warn(
                    "[AUTO-TUNING] {} — liquidez insuficiente no livro CEX para absorver {} " +
                    "(~{} USD) agredindo os Asks. Par parece seco. Usando fallback {}%.",
                    pair.id, tradeSizeBase, tradeSizeUsd, FALLBACK_THRESHOLD,
                )
                pairConfigService.updateSelfArbThreshold(pair.id, FALLBACK_THRESHOLD)
                return
            }

            val expectedSlippage = (vwap - bestAsk).divide(bestAsk, 8, RoundingMode.HALF_UP)
                .coerceAtLeast(BigDecimal.ZERO) // slippage não pode ser negativo

            val rawThreshold   = expectedSlippage.add(naturalSpread).add(NOISE_FLOOR)
            val optimalThreshold = rawThreshold
                .coerceAtLeast(THRESHOLD_FLOOR)
                .setScale(6, RoundingMode.HALF_UP)

            pairConfigService.updateSelfArbThreshold(pair.id, optimalThreshold)

            log.info(
                "[AUTO-TUNING] {} configurado com Threshold de {}% " +
                "(Slip: {}%, Spread: {}%, Ruído: 0.5%)",
                pair.id,
                optimalThreshold.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
                expectedSlippage.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
                naturalSpread.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
            )

        } catch (e: Exception) {
            log.warn(
                "[AUTO-TUNING] {} — erro ao consultar CEX durante calibração: {}. " +
                "Usando fallback {}%. Startup não será interrompido.",
                pair.id, e.message, FALLBACK_THRESHOLD,
            )
            runCatching { pairConfigService.updateSelfArbThreshold(pair.id, FALLBACK_THRESHOLD) }
        }
    }

    /**
     * Calcula o VWAP agredindo o lado Ask do livro para comprar [qty] unidades do token base.
     * Retorna null se o livro não possui liquidez suficiente para absorver a quantidade total.
     *
     * Mesmo algoritmo utilizado em `ArbEngine.computeExpectedFillPrice()`.
     */
    internal fun computeVwap(asks: List<BookLevel>, qty: BigDecimal): BigDecimal? {
        var remaining = qty
        var totalCost = BigDecimal.ZERO

        for (level in asks) {
            if (remaining <= BigDecimal.ZERO) break
            val filled = remaining.min(level.quantity)
            totalCost  = totalCost.add(filled.multiply(level.price))
            remaining  = remaining.subtract(filled)
        }

        return if (remaining > BigDecimal.ZERO) null
        else totalCost.divide(qty, 8, RoundingMode.HALF_UP)
    }
}
