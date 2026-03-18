package com.uniswap.lab.app.web.controller

import com.uniswap.lab.app.web.dto.*
import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.monitor.PriceFeed
import org.slf4j.LoggerFactory
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * API REST para dimensionamento de inventário delta-neutro.
 *
 * Calcula o capital mínimo necessário em cada lado (DEX e CEX) para
 * executar N trades consecutivos sem rebalanceamento, incluindo
 * verificação de liquidez do book atual da CEX.
 *
 * Uso: GET /api/v1/sizing/{pairId}?consecutiveTrades=3
 *
 * Exemplo de resposta indica se há liquidez suficiente para o trade size
 * configurado — útil para detectar pares sujeitos a self-arbitrage
 * antes de habilitá-los.
 */
@RestController
@RequestMapping("/api/v1/sizing")
class PairSizingController(
    private val pairConfigProvider: PairConfigProvider,
    private val priceFeed:          PriceFeed,
    private val cex:                CexTradeClient,
    private val cexRegistry:        CexClientRegistry,
) {
    private val log = LoggerFactory.getLogger(PairSizingController::class.java)

    companion object {
        private val WEI_PER_ETH = BigDecimal("1e18")
    }

    @GetMapping("/{pairId}")
    fun getSizing(
        @PathVariable pairId: String,
        @RequestParam(defaultValue = "3") consecutiveTrades: Int,
    ): ResponseEntity<PairSizingResponse> {

        // Decodifica pairId (ex: "ETH%2FUSDC" → "ETH/USDC")
        val decodedPairId = java.net.URLDecoder.decode(pairId, "UTF-8")

        val pair = pairConfigProvider.allConfiguredPairs()
            .find { it.id == decodedPairId }
            ?: return ResponseEntity.notFound().build()

        val currentPrice = priceFeed.getLatestPriceFor(pair.cexPriceFeedProductId)
            ?: run {
                log.warn("[SIZING] Preço indisponível para {}", pair.id)
                return ResponseEntity.internalServerError().build()
            }

        val tradeSizeUsd  = pair.tradeSizeUsd ?: BigDecimal("100")
        val tradeSizeBase = tradeSizeUsd
            .divide(currentPrice, pair.baseToken.decimals, RoundingMode.UP)

        // Custo de gás por trade (estimativa conservadora)
        val gasCostPerTradeEth = BigDecimal(
            ExecutionService.GAS_ESTIMATE.multiply(ExecutionService.GAS_PRICE)
        ).divide(WEI_PER_ETH, 8, RoundingMode.UP)

        // ── DEX ──────────────────────────────────────────────────────────────
        // Para N trades consecutivos DEX_BUY: precisa USDC suficiente
        // Para N trades consecutivos DEX_SELL: precisa base token suficiente
        val dexUsdcRequired = tradeSizeUsd
            .multiply(BigDecimal(consecutiveTrades))
            .add(pair.minQuoteToBuy)
            .setScale(2, RoundingMode.UP)

        val dexBaseRequired = tradeSizeBase
            .multiply(BigDecimal(consecutiveTrades))
            .setScale(pair.baseToken.decimals, RoundingMode.UP)

        val dexEthGasRequired = gasCostPerTradeEth
            .multiply(BigDecimal(consecutiveTrades))
            .add(pair.gasReserveEth)
            .setScale(6, RoundingMode.UP)

        // ── CEX ──────────────────────────────────────────────────────────────
        // Para N trades CEX_BUY (hedge de DEX_SELL): precisa USDT
        // Para N trades CEX_SELL (hedge de DEX_BUY): precisa base token
        val cexUsdtRequired = tradeSizeUsd
            .multiply(BigDecimal(consecutiveTrades))
            .add(pair.minCexQuoteReserve)
            .setScale(2, RoundingMode.UP)

        val cexBaseRequired = tradeSizeBase
            .multiply(BigDecimal(consecutiveTrades))
            .add(pair.minCexBaseReserve)
            .setScale(pair.baseToken.decimals, RoundingMode.UP)

        // Capital total estimado (DEX USDC + DEX base em USD + CEX USDT + CEX base em USD)
        val totalCapital = dexUsdcRequired
            .add(dexBaseRequired.multiply(currentPrice))
            .add(cexUsdtRequired)
            .add(cexBaseRequired.multiply(currentPrice))
            .setScale(2, RoundingMode.UP)

        // ── Verificação de liquidez ───────────────────────────────────────────
        // Verifica se o book atual tem liquidez suficiente para o trade size
        // dentro de 10bps — previne self-arbitrage
        // Usa a exchange primária do par; fallback para o cliente padrão injetado
        val pairCex = pair.cexCandidates.firstOrNull()?.exchangeId
            ?.let { cexRegistry.getClient(it) } ?: cex
        val liquidityInfo = runCatching {
            val bookDepth = pairCex.getOrderBookDepth(pair.cexTradingProductId, levels = 20)

            // Para DEX_SELL compramos na CEX (asks), para DEX_BUY vendemos (bids)
            // Verificamos o lado mais restritivo (asks — tipicamente mais raso)
            val asks = bookDepth.asks
            val bestAsk = bookDepth.bestAsk
            val bestBid = bookDepth.bestBid

            if (bestAsk <= BigDecimal.ZERO) return@runCatching null

            val maxDeviation = BigDecimal("10")
                .divide(BigDecimal("10000"), 8, RoundingMode.HALF_UP)
            val priceLimit = bestAsk.multiply(BigDecimal.ONE.add(maxDeviation))

            val availableWithin10bps = asks
                .takeWhile { it.price <= priceLimit }
                .fold(BigDecimal.ZERO) { acc, l -> acc.add(l.quantity) }

            BookLiquidityInfo(
                availableWithin10bps  = availableWithin10bps.setScale(pair.baseToken.decimals, RoundingMode.DOWN),
                bestAsk               = bestAsk,
                bestBid               = bestBid,
                adequateForTradeSize  = availableWithin10bps >= tradeSizeBase,
            )
        }.getOrNull()

        // ── Warning de self-arbitrage ─────────────────────────────────────────
        val warning = when {
            liquidityInfo == null ->
                "Não foi possível verificar liquidez do book. Verifique manualmente antes de habilitar o par."
            !liquidityInfo.adequateForTradeSize ->
                "RISCO DE SELF-ARBITRAGE: liquidez disponível (${liquidityInfo.availableWithin10bps} ${pair.baseToken.symbol} " +
                "dentro de 10bps) é menor que o trade size (${tradeSizeBase.setScale(4)} ${pair.baseToken.symbol}). " +
                "O bot moverá o próprio order book. Reduza tradeSizeUsd ou desabilite o par."
            !pair.enabled ->
                "Par desabilitado. Use este endpoint para validar liquidez antes de reabilitar."
            else -> null
        }

        return ResponseEntity.ok(
            PairSizingResponse(
                pairId               = pair.id,
                consecutiveTrades    = consecutiveTrades,
                tradeSizeUsd         = tradeSizeUsd.setScale(2, RoundingMode.HALF_UP),
                currentPriceUsd      = currentPrice.setScale(4, RoundingMode.HALF_UP),
                tradeSizeBase        = tradeSizeBase.setScale(pair.baseToken.decimals, RoundingMode.HALF_UP),
                dex = DexSizing(
                    usdcRequired      = dexUsdcRequired,
                    baseTokenRequired = dexBaseRequired,
                    ethForGasRequired = dexEthGasRequired,
                    description       = "$consecutiveTrades× DEX_BUY (USDC) + $consecutiveTrades× DEX_SELL (${pair.baseToken.symbol}) + reserva de gás",
                ),
                cex = CexSizing(
                    usdtRequired      = cexUsdtRequired,
                    baseTokenRequired = cexBaseRequired,
                    description       = "$consecutiveTrades× CEX_BUY (USDT) + $consecutiveTrades× CEX_SELL (${pair.baseToken.symbol}) + reservas mínimas",
                ),
                totalCapitalRequired = totalCapital,
                liquidity            = liquidityInfo,
                warning              = warning,
            )
        )
    }
}
