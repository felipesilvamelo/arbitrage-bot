package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.cex.BinanceTradeClient
import com.uniswap.lab.cex.OkxTradeClient
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Preflight check que garante configuração correta de leverage, margin e position mode
 * nas exchanges CEX antes do bot iniciar operação.
 *
 * Arquitetura adaptável: contratos perpétuos recebem configuração de alavancagem
 * e margem cruzada. Contratos SPOT são ignorados (visto que operam em conta padrão sem leverage).
 *
 * Para cada par ativo PERP, verifica e configura:
 *   1. Hedge mode (dual side position) — obrigatório para posições LONG + SHORT simultâneas
 *   2. Leverage = 1x — obrigatório para estratégia delta-neutra (>1x expõe a liquidação)
 *   3. Cross margin — alinhado com a estratégia (1x cross)
 *
 * Severidade: CRITICAL quando execution_enabled=true (trades reais).
 *             WARNING quando execution_enabled=false (shadow mode) — sem trades reais,
 *             falha de leverage não impede validação de spreads.
 */
@Component
class CexLeverageEnforcerCheck(
    private val pairConfigProvider: PairConfigProvider,
    private val okxTradeClient: OkxTradeClient,
    private val binanceTradeClient: BinanceTradeClient?,
    @org.springframework.beans.factory.annotation.Value("\${arbitrage.exchanges.okx.leverage:1}")
    private val okxLeverage: Int,
    @org.springframework.beans.factory.annotation.Value("\${arbitrage.exchanges.binance.leverage:1}")
    private val binanceLeverage: Int,
    @org.springframework.beans.factory.annotation.Value("\${arbitrage.configcat.flags.execution_enabled:false}")
    private val executionEnabled: Boolean = false,
) : PreflightCheck {

    override val name = "CEX_LEVERAGE"
    override val severity: CheckSeverity
        get() = if (executionEnabled) CheckSeverity.CRITICAL else CheckSeverity.WARNING

    private val log = LoggerFactory.getLogger(CexLeverageEnforcerCheck::class.java)

    override fun run(): CheckResult {
        val candidates = pairConfigProvider.activePairs()
            .flatMap { it.cexCandidates }
            .distinctBy { it.exchangeId to it.productId }

        if (candidates.isEmpty()) {
            return CheckResult(name, true, "nenhum par ativo configurado")
        }

        val perpCandidates = candidates.filter { it.tradeType == com.uniswap.lab.domain.models.CexTradeType.PERP }
        val spotCandidates = candidates.filter { it.tradeType == com.uniswap.lab.domain.models.CexTradeType.SPOT }
        
        if (spotCandidates.isNotEmpty()) {
            log.info("[CEX_LEVERAGE] Ignorando configuração de leverage para pares SPOT: {}", spotCandidates.map { "${it.exchangeId}:${it.productId}" })
        }

        val failures = mutableListOf<String>()

        // ── OKX ──────────────────────────────────────────────────────────────
        val okxCandidates = perpCandidates.filter { it.exchangeId.uppercase() == "OKX" }
        if (okxCandidates.isNotEmpty()) {
            // 1. Ensure hedge mode
            if (!okxTradeClient.ensureHedgeMode()) {
                failures.add("OKX: falha ao configurar hedge mode (long_short_mode)")
            }
            // 2. Ensure leverage for each instrument
            for (candidate in okxCandidates) {
                val currentLever = okxTradeClient.getLeverage(candidate.productId)
                if (currentLever != null && currentLever != okxLeverage) {
                    log.warn("[CEX_LEVERAGE] OKX {} leverage atual={}x — configurando para {}x",
                        candidate.productId, currentLever, okxLeverage)
                }
                if (!okxTradeClient.setLeverage(candidate.productId, leverage = okxLeverage)) {
                    failures.add("OKX: falha ao setar leverage ${okxLeverage}x para ${candidate.productId}")
                }
            }
        }

        // ── BINANCE ──────────────────────────────────────────────────────────
        val binanceCandidates = perpCandidates.filter { it.exchangeId.uppercase() == "BINANCE" }
        if (binanceCandidates.isNotEmpty()) {
            val client = binanceTradeClient
            if (client == null) {
                log.warn("[CEX_LEVERAGE] BINANCE: pares configurados no banco mas BINANCE_API_KEY não definido — exchange ignorada (não habilitada).")
            } else {
                // 1. Ensure hedge mode
                if (!client.ensureHedgeMode()) {
                    failures.add("BINANCE: falha ao configurar hedge mode (dualSidePosition=true)")
                }
                // 2. Ensure leverage + cross margin for each symbol
                for (candidate in binanceCandidates) {
                    if (!client.setLeverage(candidate.productId, leverage = binanceLeverage)) {
                        failures.add("BINANCE: falha ao setar leverage ${binanceLeverage}x para ${candidate.productId}")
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
            val summary = perpCandidates.joinToString(", ") { "${it.exchangeId}:${it.productId}" }.ifEmpty { "sem PERPs" }
            CheckResult(name, true, "leverage (OKX=${okxLeverage}x, BINANCE=${binanceLeverage}x) cross + hedge mode: $summary", severity)
        } else {
            CheckResult(name, false,
                "falha em ${failures.size} configuração(ões) de leverage: ${failures.joinToString("; ")}", severity)
        }
    }
}
