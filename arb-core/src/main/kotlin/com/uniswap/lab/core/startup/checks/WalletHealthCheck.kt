package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import com.uniswap.lab.domain.models.CexTradeType
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Verifica saúde da carteira DEX antes do bot iniciar.
 *
 * Comportamento adaptativo por tipo de par ativo:
 *
 * - **PERP-only**: verifica apenas ETH (gas reserve). USDC DEX não é exigido —
 *   contratos perpétuos operam com margem USDT na CEX, não com USDC on-chain.
 *
 * - **Com SPOT**: verifica ETH + USDC DEX mínimo. SPOT requer USDC para a leg
 *   de compra on-chain (DEX_BUY).
 *
 * - **Misto (PERP + SPOT)**: aplica critérios de SPOT (mais restritivo).
 *
 * ETH é sempre verificado — necessário para pagar gas das transações on-chain
 * independente da estratégia.
 */
@Component
class WalletHealthCheck(
    private val wallet:      WalletManager,
    private val pairConfig:  PairConfigProvider,
    @Value("\${arbitrage.tokens.usdc}") private val usdcAddress: String,
    @Value("\${hedge.min-dex-eth-reserve:0.005}") private val minEth: BigDecimal,
    @Value("\${wallet.min-usdc:10.0}") private val minUsdc: BigDecimal,
) : PreflightCheck {
    override val name = "WALLET_HEALTH"

    private val WEI_PER_ETH   = BigDecimal("1e18")
    private val USDC_DECIMALS = BigDecimal("1000000")

    override fun run(): CheckResult = runCatching {
        val address   = wallet.walletAddress
        val ethWei    = wallet.getEthBalanceRaw(address)
        val ethBal    = BigDecimal(ethWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
        val shortAddr = "${address.take(6)}…${address.takeLast(4)}"

        // Determina se qualquer par ativo requer SPOT (USDC DEX)
        val hasSpotPair = pairConfig.activePairs()
            .any { pair -> pair.cexCandidates.any { it.tradeType == CexTradeType.SPOT } }

        // ── Verificação ETH (sempre obrigatória — gas on-chain) ──────────────
        if (ethWei == BigInteger.ZERO)
            return CheckResult(name, false, "saldo ETH zero em $address — impossível pagar gas")

        val ethStatus  = if (ethBal >= minEth) "✅" else "⚠️ abaixo da reserva de gas"
        val ethDetail  = "ETH gas: $ethBal ETH $ethStatus"

        // ── Verificação USDC (apenas se houver par SPOT ativo) ───────────────
        val usdcDetail = if (hasSpotPair) {
            val usdcWei = wallet.getErc20BalanceRaw(usdcAddress, address)
            val usdcBal = BigDecimal(usdcWei).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
            when {
                usdcBal < minUsdc ->
                    "USDC DEX: \$$usdcBal ⚠️ abaixo do mínimo operacional (\$$minUsdc)"
                else ->
                    "USDC DEX: \$$usdcBal ✅"
            }
        } else {
            "USDC DEX: não exigido (PERP-only — capital na CEX)"
        }

        CheckResult(name, true, "$shortAddr | $ethDetail | $usdcDetail")
    }.getOrElse { ex ->
        CheckResult(name, false, ex.message ?: "erro desconhecido")
    }
}
