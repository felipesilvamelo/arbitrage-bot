package com.uniswap.lab.app.startup

import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.config.AutoTuneProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.engine.BaseArbEngine.Companion.DEFAULT_PRICE_IMPACT_EST_PCT
import com.uniswap.lab.persistence.pair.PairConfigService
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Calibra dinamicamente três parâmetros de cada par ativo no startup:
 * 1. [PairConfig.selfArbThresholdPct]  — via VWAP do livro CEX
 * 2. [PairConfig.cexBalanceBufferPct]  — via spread natural do livro CEX
 * 3. [PairConfig.priceImpactEstPct]    — via liquidez real da pool Uniswap V4 (RPC)
 *
 * ## Toggle de sobrescrita
 * Controlado por `arbitrage.auto-tune.overwrite` (ver [AutoTuneProperties]):
 * - `false` (padrão): calibra apenas parâmetros com valor **NULL** no banco.
 *   Preserva valores manuais e resultados de runs anteriores.
 * - `true`: força recalibração de todos os parâmetros a cada startup.
 *
 * ## Algoritmo — selfArbThresholdPct
 * 1. Consulta o livro de ordens da CEX (20 níveis)
 * 2. Converte `tradeSizeUsd` → `tradeSizeBase` usando o `bestAsk`
 * 3. Calcula o `naturalSpread` = `(bestAsk - bestBid) / bestAsk`
 * 4. Calcula o VWAP agredindo os Asks para a quantidade `tradeSizeBase`
 * 5. `expectedSlippage` = `(vwap - bestAsk) / bestAsk`
 * 6. `optimalThreshold` = `expectedSlippage + naturalSpread + 0.005` (ruído fixo 0.5%)
 * 7. Aplica floor de [THRESHOLD_FLOOR]
 *
 * ## Algoritmo — cexBalanceBufferPct
 * Usa o `naturalSpread` já calculado e aplica lógica por faixas:
 * - spread < 0.1% → 1.001 (pares líquidos como ETH)
 * - spread < 0.3% → 1.005 (padrão)
 * - spread < 0.7% → 1.010 (altcoins moderadamente voláteis)
 * - spread ≥ 0.7% → 1.015 (altcoins muito voláteis)
 *
 * ## Algoritmo — priceImpactEstPct
 * Usa a fórmula de reserva virtual do AMM (mesma de [ArbEngine.computePriceImpact]):
 * 1. Busca a liquidez L da pool via RPC (PoolStateReader)
 * 2. Busca o preço DEX atual
 * 3. Calcula sqrtPrice → vReserve → impact = amountRaw / vReserve
 * 4. Aplica [PRICE_IMPACT_FLOOR] e [PRICE_IMPACT_CAP]
 *
 * ## Fallbacks
 * - `tradeSizeUsd == null` (par com sizing dinâmico): grava [FALLBACK_THRESHOLD] + WARN
 * - Livro com liquidez insuficiente para calcular VWAP: grava [FALLBACK_THRESHOLD] + WARN
 * - Qualquer exceção de I/O da CEX: grava [FALLBACK_THRESHOLD] / [CEX_BUFFER_FALLBACK] + WARN
 * - Pool sem liquidez ou erro RPC: grava [PRICE_IMPACT_FALLBACK] + WARN
 *
 * ## Ordem de execução
 * - @Order(1): [com.uniswap.lab.core.startup.StartupHealthCheck] — valida CEX API, RPC, wallet
 * - @Order(2): [ThresholdCalibrationRunner] — calibra todos os parâmetros com liquidez real
 * - @Order(3): [StartupEquityRunner] — snapshot de equity
 */
@Component
@Order(2)
class ThresholdCalibrationRunner(
    private val pairConfigProvider: PairConfigProvider,
    private val pairConfigService:  PairConfigService,
    private val cexTradeClient:     CexTradeClient,
    private val poolReader:         PoolStateReader,
    private val autoTuneProperties: AutoTuneProperties,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(ThresholdCalibrationRunner::class.java)

    companion object {
        /** 0.5% — ruído de mercado adicionado ao threshold calculado */
        private val NOISE_FLOOR = BigDecimal("0.005")

        /** 0.5% — threshold mínimo absoluto, evita valores irrealistas em pares super-líquidos */
        private val THRESHOLD_FLOOR = BigDecimal("0.005")

        /** 2% — threshold conservador usado como fallback quando a calibração não é possível */
        private val FALLBACK_THRESHOLD = BigDecimal("0.02")

        /** 1% — buffer CEX conservador usado como fallback quando a CEX está inacessível */
        private val CEX_BUFFER_FALLBACK = BigDecimal("1.010")

        /** 50 bps — floor de impacto usado quando a pool está seca ou RPC falha */
        private val PRICE_IMPACT_FALLBACK = BigDecimal("0.005")

        /** 1 bp — impacto mínimo absoluto (piso de segurança) */
        private val PRICE_IMPACT_FLOOR = BigDecimal("0.0001")

        /** 100 bps — impacto máximo calibrável (acima disso a pool é inutilizável) */
        private val PRICE_IMPACT_CAP = BigDecimal("0.01")

        private const val ORDER_BOOK_LEVELS = 20
    }

    override fun run(args: ApplicationArguments) {
        val pairs = pairConfigProvider.activePairs()
        log.info(
            "[AUTO-TUNING] Iniciando calibração para {} par(es). overwrite={}",
            pairs.size, autoTuneProperties.overwrite,
        )

        for (pair in pairs) {
            val shouldTuneThreshold = autoTuneProperties.overwrite || pair.selfArbThresholdPct == null
            val shouldTuneBuffer    = autoTuneProperties.overwrite || pair.cexBalanceBufferPct == null
            val shouldTuneImpact    = autoTuneProperties.overwrite || pair.priceImpactEstPct   == null

            if (!shouldTuneThreshold && !shouldTuneBuffer && !shouldTuneImpact) {
                log.info(
                    "[AUTO-TUNING] {} — todos os parâmetros já configurados, calibração ignorada " +
                    "(threshold={}, buffer={}, impact={}).",
                    pair.id, pair.selfArbThresholdPct, pair.cexBalanceBufferPct, pair.priceImpactEstPct,
                )
                continue
            }

            calibrate(pair, shouldTuneThreshold, shouldTuneBuffer, shouldTuneImpact)
        }
    }

    private fun calibrate(
        pair:               PairConfig,
        shouldTuneThreshold: Boolean,
        shouldTuneBuffer:    Boolean,
        shouldTuneImpact:    Boolean,
    ) {
        // ─── Fetch livro de ordens (compartilhado por threshold + buffer) ──────
        val bookData = if (shouldTuneThreshold || shouldTuneBuffer) fetchBook(pair) else null

        // ─── selfArbThresholdPct ──────────────────────────────────────────────
        if (shouldTuneThreshold) {
            calibrateSelfArbThreshold(pair, bookData)
        }

        // ─── cexBalanceBufferPct (reutiliza spread já calculado) ──────────────
        if (shouldTuneBuffer) {
            val naturalSpread = bookData?.naturalSpread
            if (naturalSpread != null) {
                calibrateCexBuffer(pair, naturalSpread)
            } else {
                log.warn(
                    "[AUTO-TUNING] {} — livro CEX indisponível para calibrar buffer. " +
                    "Usando fallback {}.",
                    pair.id, CEX_BUFFER_FALLBACK,
                )
                runCatching { pairConfigService.updateCexBalanceBuffer(pair.id, CEX_BUFFER_FALLBACK) }
            }
        }

        // ─── priceImpactEstPct (independente — consulta RPC) ─────────────────
        if (shouldTuneImpact) {
            calibratePriceImpact(pair, bookData?.bestAsk, pair.tradeSizeUsd)
        }
    }

    // ─── selfArbThresholdPct ─────────────────────────────────────────────────

    private fun calibrateSelfArbThreshold(pair: PairConfig, bookData: BookData?) {
        if (bookData == null) {
            log.warn(
                "[AUTO-TUNING] {} — livro CEX indisponível para calibrar threshold. " +
                "Usando fallback {}%.",
                pair.id, FALLBACK_THRESHOLD,
            )
            runCatching { pairConfigService.updateSelfArbThreshold(pair.id, FALLBACK_THRESHOLD) }
            return
        }

        val (book, bestBid, bestAsk, naturalSpread) = bookData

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
            .coerceAtLeast(BigDecimal.ZERO)

        val optimalThreshold = expectedSlippage.add(naturalSpread).add(NOISE_FLOOR)
            .coerceAtLeast(THRESHOLD_FLOOR)
            .setScale(6, RoundingMode.HALF_UP)

        pairConfigService.updateSelfArbThreshold(pair.id, optimalThreshold)

        log.info(
            "[AUTO-TUNING] {} selfArbThreshold = {}% " +
            "(Slip: {}%, Spread: {}%, Ruído: 0.5%)",
            pair.id,
            optimalThreshold.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
            expectedSlippage.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
            naturalSpread.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
        )
    }

    // ─── cexBalanceBufferPct ─────────────────────────────────────────────────

    /**
     * Calibra o multiplicador de verificação de saldo CEX baseado no spread natural do livro.
     *
     * Um spread apertado indica mercado líquido com baixa volatilidade intra-tick;
     * um spread largo indica mercado volátil onde o preço pode mover entre a verificação
     * e a execução, causando rejeição da ordem por insuficiência de saldo.
     *
     * IMPORTANTE: o buffer afeta APENAS a verificação prévia de saldo (checkCexBalance),
     * nunca o tamanho da ordem enviada à CEX — em conformidade com a Constituição Delta-Neutra.
     */
    private fun calibrateCexBuffer(pair: PairConfig, naturalSpread: BigDecimal) {
        val buffer = when {
            naturalSpread < BigDecimal("0.001") -> BigDecimal("1.001")  // < 0.1%: ETH-like, muito líquido
            naturalSpread < BigDecimal("0.003") -> BigDecimal("1.005")  // < 0.3%: padrão
            naturalSpread < BigDecimal("0.007") -> BigDecimal("1.010")  // < 0.7%: altcoin moderada
            else                               -> BigDecimal("1.015")  // ≥ 0.7%: altcoin muito volátil
        }

        pairConfigService.updateCexBalanceBuffer(pair.id, buffer)

        log.info(
            "[AUTO-TUNING] {} cexBalanceBuffer = {} (spread natural: {}%)",
            pair.id,
            buffer,
            naturalSpread.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
        )
    }

    // ─── priceImpactEstPct ───────────────────────────────────────────────────

    /**
     * Calibra o floor/fallback de impacto de preço DEX com base na liquidez real da pool.
     *
     * Usa a mesma fórmula de reserva virtual do [ArbEngine.computePriceImpact]:
     * impact = amountRaw / vReserve, onde vReserve = L / sqrtPrice (ou L × sqrtPrice).
     *
     * Para pools rasas (alta impact), o floor será alto, exigindo spreads maiores para
     * compensar o slippage invisível — evitando trades com P&L superestimado.
     */
    private fun calibratePriceImpact(
        pair:         PairConfig,
        bestAsk:      BigDecimal?,
        tradeSizeUsd: BigDecimal?,
    ) {
        try {
            val liquidity = poolReader.fetchPoolLiquidity(pair)
            val dexPrice  = poolReader.fetchDexPrice(pair)

            if (liquidity == null || liquidity == BigInteger.ZERO ||
                dexPrice == null || dexPrice <= BigDecimal.ZERO
            ) {
                log.warn(
                    "[AUTO-TUNING] {} — pool sem liquidez ou preço indisponível. " +
                    "Usando fallback de impacto {}%.",
                    pair.id,
                    PRICE_IMPACT_FALLBACK.multiply(BigDecimal("100")),
                )
                pairConfigService.updatePriceImpactEstPct(pair.id, PRICE_IMPACT_FALLBACK)
                return
            }

            // Usa tradeSizeUsd do par ou, se não disponível, 1% do bestAsk como proxy mínimo
            val tradeSize = tradeSizeUsd
                ?: bestAsk?.multiply(BigDecimal("0.01"))
                ?: dexPrice.multiply(BigDecimal("0.01"))

            // Replica a fórmula de ArbEngine.computePriceImpact() para DEX_BUY (agride quote)
            val priceRaw = if (pair.baseIsToken0)
                dexPrice.divide(pair.decimalAdjustment, 30, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(dexPrice, 30, RoundingMode.HALF_UP)

            val sqrtPrice = priceRaw.sqrt(java.math.MathContext(30))
            val L         = BigDecimal(liquidity)
            val amountRaw = tradeSize.multiply(BigDecimal.TEN.pow(pair.quoteToken.decimals))
            val vReserve  = L.divide(sqrtPrice, 30, RoundingMode.HALF_UP)

            if (vReserve <= BigDecimal.ZERO) {
                log.warn(
                    "[AUTO-TUNING] {} — reserva virtual zero (pool inválida). " +
                    "Usando fallback de impacto {}%.",
                    pair.id,
                    PRICE_IMPACT_FALLBACK.multiply(BigDecimal("100")),
                )
                pairConfigService.updatePriceImpactEstPct(pair.id, PRICE_IMPACT_FALLBACK)
                return
            }

            val impact = amountRaw.divide(vReserve, 8, RoundingMode.HALF_UP)
                .coerceAtLeast(PRICE_IMPACT_FLOOR)
                .coerceAtMost(PRICE_IMPACT_CAP)
                .setScale(6, RoundingMode.HALF_UP)

            pairConfigService.updatePriceImpactEstPct(pair.id, impact)

            log.info(
                "[AUTO-TUNING] {} priceImpactEstPct = {}% (liquidez: {}, tradeSize: \${})",
                pair.id,
                impact.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
                liquidity,
                tradeSize.setScale(2, RoundingMode.HALF_UP),
            )

        } catch (e: Exception) {
            log.warn(
                "[AUTO-TUNING] {} — erro ao calcular impacto de preço DEX: {}. " +
                "Usando fallback {}%. Startup não será interrompido.",
                pair.id, e.message,
                PRICE_IMPACT_FALLBACK.multiply(BigDecimal("100")),
            )
            runCatching { pairConfigService.updatePriceImpactEstPct(pair.id, PRICE_IMPACT_FALLBACK) }
        }
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Busca o livro de ordens da CEX e computa os dados derivados necessários.
     * Retorna null se o livro estiver vazio ou se houver erro de I/O.
     */
    private fun fetchBook(pair: PairConfig): BookData? {
        return try {
            val book    = cexTradeClient.getOrderBookDepth(pair.cexTradingProductId, ORDER_BOOK_LEVELS)
            val bestBid = book.bestBid
            val bestAsk = book.bestAsk

            if (bestAsk <= BigDecimal.ZERO || bestBid <= BigDecimal.ZERO) {
                log.warn(
                    "[AUTO-TUNING] {} — book vazio (bid={}, ask={}). " +
                    "Calibração via livro indisponível.",
                    pair.id, bestBid, bestAsk,
                )
                null
            } else {
                val naturalSpread = (bestAsk - bestBid).divide(bestAsk, 8, RoundingMode.HALF_UP)
                BookData(book, bestBid, bestAsk, naturalSpread)
            }
        } catch (e: Exception) {
            log.warn(
                "[AUTO-TUNING] {} — erro ao consultar CEX durante calibração: {}. " +
                "Startup não será interrompido.",
                pair.id, e.message,
            )
            null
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

    /** Dados derivados do livro de ordens, calculados uma única vez por par. */
    private data class BookData(
        val book:          OrderBookDepth,
        val bestBid:       BigDecimal,
        val bestAsk:       BigDecimal,
        val naturalSpread: BigDecimal,
    )
}
