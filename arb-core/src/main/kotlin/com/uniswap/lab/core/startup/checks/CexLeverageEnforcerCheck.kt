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
 * e margem cruzada per-par. Contratos SPOT são ignorados (operam em conta padrão sem leverage).
 *
 * Para cada par PERP ativo, verifica e configura:
 *   1. Hedge mode (dual side position) — obrigatório para posições LONG + SHORT simultâneas
 *   2. Leverage per-par (lido de [com.uniswap.lab.domain.models.CexExchangeConfig.leverage])
 *      — propaga o valor configurado no banco (V33) para a exchange
 *   3. Cross margin — alinhado com a estratégia delta-neutra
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
            log.info("[CEX_LEVERAGE] Ignorando configuração de leverage para pares SPOT: {}",
                spotCandidates.map { "${it.exchangeId}:${it.productId}" })
        }

        val failures = mutableListOf<String>()

        // ── OKX ──────────────────────────────────────────────────────────────
        val okxCandidates = perpCandidates.filter { it.exchangeId.uppercase() == "OKX" }
        if (okxCandidates.isNotEmpty()) {
            // 1. Ensure hedge mode
            if (!okxTradeClient.ensureHedgeMode()) {
                failures.add("OKX: falha ao configurar hedge mode (long_short_mode)")
            }
            // 2. Ensure leverage per instrument (lido do banco)
            for (candidate in okxCandidates) {
                val targetLever = candidate.leverage.coerceAtLeast(1)
                val currentLever = okxTradeClient.getLeverage(candidate.productId)
                if (currentLever != null && currentLever != targetLever) {
                    log.warn("[CEX_LEVERAGE] OKX {} leverage atual={}x — configurando para {}x",
                        candidate.productId, currentLever, targetLever)
                }
                if (!okxTradeClient.setLeverage(candidate.productId, leverage = targetLever)) {
                    failures.add("OKX: falha ao setar leverage ${targetLever}x para ${candidate.productId}")
                } else {
                    log.info("[CEX_LEVERAGE] OKX {} configurado para {}x cross", candidate.productId, targetLever)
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
                // 2. Ensure leverage + cross margin per symbol (lido do banco)
                for (candidate in binanceCandidates) {
                    val targetLever = candidate.leverage.coerceAtLeast(1)
                    if (!client.setLeverage(candidate.productId, leverage = targetLever)) {
                        failures.add("BINANCE: falha ao setar leverage ${targetLever}x para ${candidate.productId}")
                    } else {
                        log.info("[CEX_LEVERAGE] BINANCE {} configurado para {}x cross", candidate.productId, targetLever)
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
            val summary = perpCandidates.joinToString(", ") { "${it.exchangeId}:${it.productId}=${it.leverage}x" }
                .ifEmpty { "sem PERPs" }
            CheckResult(name, true, "leverage per-par + cross + hedge mode: $summary", severity)
        } else {
            CheckResult(name, false,
                "falha em ${failures.size} configuração(ões) de leverage: ${failures.joinToString("; ")}", severity)
        }
    }
}
