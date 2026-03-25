package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.BinanceTradeClient
import com.uniswap.lab.cex.OkxTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Preflight check que garante configuração correta de leverage, margin e position mode
 * nas exchanges CEX antes do bot iniciar operação PERP.
 *
 * Para cada par com tradeType=PERP, verifica e configura:
 *   1. Hedge mode (dual side position) — obrigatório para posições LONG + SHORT simultâneas
 *   2. Leverage = 1x — obrigatório para estratégia delta-neutra (>1x expõe a liquidação)
 *   3. Cross margin — alinhado com a estratégia (1x cross)
 *
 * Severidade: CRITICAL — se não conseguir configurar, bloqueia o boot.
 * Racional: operar PERP com leverage != 1x ou modo errado causa perda de capital.
 */
@Component
class CexLeverageEnforcerCheck(
    private val pairConfigProvider: PairConfigProvider,
    private val okxTradeClient: OkxTradeClient,
    private val binanceTradeClient: BinanceTradeClient?,
) : PreflightCheck {

    override val name = "CEX_LEVERAGE"
    override val severity = CheckSeverity.CRITICAL

    private val log = LoggerFactory.getLogger(CexLeverageEnforcerCheck::class.java)

    override fun run(): CheckResult {
        val activePairs = pairConfigProvider.activePairs()
        val perpCandidates = activePairs
            .flatMap { it.cexCandidates }
            .filter { it.tradeType == CexTradeType.PERP }
            .distinctBy { it.exchangeId to it.productId }

        if (perpCandidates.isEmpty()) {
            return CheckResult(name, true, "nenhum par PERP ativo — leverage check não necessário")
        }

        val failures = mutableListOf<String>()

        // ── OKX ──────────────────────────────────────────────────────────────
        val okxPerps = perpCandidates.filter { it.exchangeId.uppercase() == "OKX" }
        if (okxPerps.isNotEmpty()) {
            // 1. Ensure hedge mode
            if (!okxTradeClient.ensureHedgeMode()) {
                failures.add("OKX: falha ao configurar hedge mode (long_short_mode)")
            }
            // 2. Ensure 1x leverage for each PERP instrument
            for (candidate in okxPerps) {
                val currentLever = okxTradeClient.getLeverage(candidate.productId)
                if (currentLever != null && currentLever != 1) {
                    log.warn("[CEX_LEVERAGE] OKX {} leverage atual={}x — configurando para 1x",
                        candidate.productId, currentLever)
                }
                if (!okxTradeClient.setLeverage(candidate.productId, leverage = 1)) {
                    failures.add("OKX: falha ao setar leverage 1x para ${candidate.productId}")
                }
            }
        }

        // ── BINANCE ──────────────────────────────────────────────────────────
        val binancePerps = perpCandidates.filter { it.exchangeId.uppercase() == "BINANCE" }
        if (binancePerps.isNotEmpty()) {
            val client = binanceTradeClient
            if (client == null) {
                failures.add("BINANCE: pares PERP configurados mas BinanceTradeClient não disponível")
            } else {
                // 1. Ensure hedge mode
                if (!client.ensureHedgeMode()) {
                    failures.add("BINANCE: falha ao configurar hedge mode (dualSidePosition=true)")
                }
                // 2. Ensure 1x leverage + cross margin for each symbol
                for (candidate in binancePerps) {
                    if (!client.setLeverage(candidate.productId, leverage = 1)) {
                        failures.add("BINANCE: falha ao setar leverage 1x para ${candidate.productId}")
                    }
                    if (!client.setMarginType(candidate.productId, marginType = "CROSSED")) {
                        failures.add("BINANCE: falha ao setar margin type CROSSED para ${candidate.productId}")
                    }
                    // Registra símbolo como Futures para roteamento correto de depth/ticker
                    client.registerFuturesSymbol(candidate.productId)
                }
            }
        }

        return if (failures.isEmpty()) {
            val summary = perpCandidates.joinToString(", ") { "${it.exchangeId}:${it.productId}" }
            CheckResult(name, true, "leverage 1x cross + hedge mode verificado: $summary")
        } else {
            CheckResult(name, false,
                "falha em ${failures.size} configuração(ões): ${failures.joinToString("; ")}")
        }
    }
}
