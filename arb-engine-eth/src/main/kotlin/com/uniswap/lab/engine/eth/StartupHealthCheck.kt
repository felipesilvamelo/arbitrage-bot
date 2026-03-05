package com.uniswap.lab.engine.eth

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.HedgedExecutionService
import com.uniswap.lab.core.exchange.CexInventoryService
import com.uniswap.lab.monitor.CoinbasePriceFeed
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Preflight check executado antes do ApplicationReadyEvent (e portanto antes de
 * [EthArbEngine.performStartupRebalance] e do início do loop de arbitragem).
 *
 * Verifica:
 *   1. RPC / DEX    — lê o preço DEX via StateView para confirmar RPC + contrato acessíveis
 *   2. Wallet       — confirma saldo ETH > 0 e exibe ETH + USDC
 *   3. Coinbase API — faz um refresh de saldos para validar credenciais e conectividade
 *   4. Feed CEX     — aguarda o primeiro tick do WebSocket Coinbase (até [FEED_WAIT_ATTEMPTS] s)
 *
 * Se qualquer check crítico falhar, lança [IllegalStateException] e o bot não sobe.
 */
@Component
@Order(1)
class StartupHealthCheck(
    private val walletManager: WalletManager,
    private val execution: ExecutionService,
    private val hedged: HedgedExecutionService,
    private val cexInventory: CexInventoryService,
    private val priceFeed: CoinbasePriceFeed,
    @Value("\${arbitrage.tokens.usdc}")
    private val usdcAddress: String,
    @Value("\${coinbase.taker-fee-pct:0.0075}")
    private val configuredTakerFee: java.math.BigDecimal,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(StartupHealthCheck::class.java)

    companion object {
        private val WEI_PER_ETH   = BigDecimal("1e18")
        private val USDC_DECIMALS = BigDecimal("1000000")
        private val MIN_ETH_GAS   = BigDecimal("0.005")
        private const val FEED_WAIT_ATTEMPTS = 15
        private const val FEED_WAIT_MS       = 1_000L
    }

    private data class CheckResult(val label: String, val ok: Boolean, val detail: String)

    override fun run(args: ApplicationArguments) {
        log.info("[PREFLIGHT] ════════════════════════════════════════════")
        log.info("[PREFLIGHT]     Verificando conexões antes de iniciar   ")
        log.info("[PREFLIGHT] ════════════════════════════════════════════")

        val criticalResults = listOf(
            checkRpc(),
            checkWallet(),
            checkCoinbase(),
            checkPriceFeed(),
        )
        val takerFeeResult = checkTakerFee()
        val orphanResult   = checkOrphanedHedge()
        val allResults     = criticalResults + takerFeeResult + orphanResult

        log.info("[PREFLIGHT] ────────────────────────────────────────────")
        allResults.forEach { r ->
            if (r.ok) log.info( "[PREFLIGHT]  OK  {}  {}", r.label.padEnd(12), r.detail)
            else      log.error("[PREFLIGHT]  FALHA {}  {}", r.label.padEnd(9), r.detail)
        }
        log.info("[PREFLIGHT] ────────────────────────────────────────────")

        // Apenas os checks críticos bloqueiam o startup; o check de hedge órfão é informativo.
        val failed = criticalResults.filter { !it.ok }
        if (failed.isNotEmpty()) {
            throw IllegalStateException(
                "[PREFLIGHT] Bot não iniciou — ${failed.size} check(s) falharam: " +
                failed.joinToString(", ") { it.label }
            )
        }

        log.info("[PREFLIGHT]  Todas as verificações passaram. Iniciando.")
        log.info("[PREFLIGHT] ════════════════════════════════════════════")
    }

    // ─── Checks ───────────────────────────────────────────────────────────────

    /** Lê preço DEX via RPC — valida conectividade, chain ID e contrato. */
    private fun checkRpc(): CheckResult = runCatching {
        val price = execution.fetchDexPrice()
        if (price == null || price <= BigDecimal.ZERO)
            CheckResult("RPC/DEX", false, "preço DEX indisponível ou zero")
        else
            CheckResult("RPC/DEX", true, "DEX price = \$${price.setScale(2, RoundingMode.HALF_UP)}")
    }.getOrElse { ex ->
        CheckResult("RPC/DEX", false, ex.message ?: "erro desconhecido")
    }

    /** Lê saldos on-chain da EOA — falha se ETH = 0 (sem gás para operar). */
    private fun checkWallet(): CheckResult = runCatching {
        val address = walletManager.walletAddress
        val ethWei  = walletManager.getEthBalanceRaw(address)
        val ethBal  = BigDecimal(ethWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
        val usdcWei = walletManager.getErc20BalanceRaw(usdcAddress, address)
        val usdcBal = BigDecimal(usdcWei).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)

        val shortAddr = "${address.take(6)}…${address.takeLast(4)}"

        when {
            ethWei == BigInteger.ZERO ->
                CheckResult("Wallet", false, "saldo ETH zero em $address")
            ethBal < MIN_ETH_GAS ->
                CheckResult("Wallet", true,
                    "$shortAddr | ETH: $ethBal [abaixo da reserva de gas] | USDC: \$$usdcBal")
            else ->
                CheckResult("Wallet", true,
                    "$shortAddr | ETH: $ethBal | USDC: \$$usdcBal")
        }
    }.getOrElse { ex ->
        CheckResult("Wallet", false, ex.message ?: "erro desconhecido")
    }

    /**
     * Chama a API Coinbase para buscar saldos — valida credenciais e conectividade.
     * Um 401 aqui significa COINBASE_KEY_ID/COINBASE_PRIVATE_KEY incorretos ou expirados.
     */
    private fun checkCoinbase(): CheckResult = runCatching {
        val snap = cexInventory.refreshBalances()
            ?: return CheckResult(
                "Coinbase", false,
                "falha ao obter saldos — verifique COINBASE_KEY_ID, COINBASE_PRIVATE_KEY e permissão 'Advanced Trade'",
            )
        CheckResult(
            "Coinbase", true,
            "ETH: ${snap.ethBalance.setScale(6, RoundingMode.HALF_UP)} | USD: \$${snap.usdBalance.setScale(2, RoundingMode.HALF_UP)}",
        )
    }.getOrElse { ex ->
        CheckResult("Coinbase", false, ex.message ?: "erro desconhecido")
    }

    /** Aguarda o primeiro tick do WebSocket Coinbase (até [FEED_WAIT_ATTEMPTS] s). */
    private fun checkPriceFeed(): CheckResult {
        for (attempt in 1..FEED_WAIT_ATTEMPTS) {
            val price = priceFeed.getLatestPrice()
            if (price != null && price > BigDecimal.ZERO) {
                return CheckResult("Feed CEX", true,
                    "ETH/USD = \$${price.setScale(2, RoundingMode.HALF_UP)}")
            }
            if (attempt < FEED_WAIT_ATTEMPTS) {
                log.info("[PREFLIGHT]  … Feed CEX: aguardando WebSocket ({}/{})", attempt, FEED_WAIT_ATTEMPTS)
                Thread.sleep(FEED_WAIT_MS)
            }
        }
        return CheckResult("Feed CEX", false,
            "sem preço após ${FEED_WAIT_ATTEMPTS}s — WebSocket desconectado?")
    }

    /**
     * Consulta o fee tier real da conta e compara com [configuredTakerFee].
     * Check não bloqueante — divergência gera aviso mas não impede o startup.
     * Tolerância: diferença > 0.0001 (1 bp) para ignorar arredondamentos.
     */
    private fun checkTakerFee(): CheckResult = runCatching {
        val actual = cexInventory.fetchTakerFeeRate()
            ?: return CheckResult("TakerFee", false, "não foi possível consultar a taxa atual na Coinbase")

        val pct = { v: java.math.BigDecimal -> "${v.multiply(java.math.BigDecimal("100")).setScale(4, RoundingMode.HALF_UP)}%" }
        val diff = (actual - configuredTakerFee).abs()
        val tolerance = java.math.BigDecimal("0.0001")

        if (diff > tolerance) {
            log.warn(
                "[PREFLIGHT] ⚠ TAXA CEX DESATUALIZADA — configurado: {} | real Coinbase: {} | " +
                "Atualize 'coinbase.taker-fee-pct: {}' no application.yml",
                pct(configuredTakerFee), pct(actual), actual.toPlainString(),
            )
            CheckResult(
                "TakerFee", true,
                "⚠ DIVERGÊNCIA: configurado=${pct(configuredTakerFee)} real=${pct(actual)} — atualize coinbase.taker-fee-pct",
            )
        } else {
            CheckResult("TakerFee", true, "configurado=${pct(configuredTakerFee)} | real=${pct(actual)} ✓")
        }
    }.getOrElse { ex ->
        CheckResult("TakerFee", false, ex.message ?: "erro desconhecido")
    }

    /**
     * Verifica se há posição CEX órfã persistida no journal e tenta revertê-la.
     * Check não bloqueante — uma falha aqui gera alerta mas não impede o startup.
     */
    private fun checkOrphanedHedge(): CheckResult = runCatching {
        val found = hedged.reconcileOrphanedEntry()
        if (found)
            CheckResult("Orphan", true, "posição órfã encontrada e processada — veja Telegram")
        else
            CheckResult("Orphan", true, "nenhuma posição órfã")
    }.getOrElse { ex ->
        log.error("[PREFLIGHT] Falha na reconciliação de hedge órfão: {}", ex.message, ex)
        CheckResult("Orphan", false, "falha na reconciliação: ${ex.message}")
    }
}
