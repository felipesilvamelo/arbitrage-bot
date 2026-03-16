package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

@Component
class WalletHealthCheck(
    private val wallet: WalletManager,
    @Value("\${arbitrage.tokens.usdc}") private val usdcAddress: String,
    @Value("\${hedge.min-dex-eth-reserve:0.005}") private val minEth: BigDecimal,
    @Value("\${wallet.min-usdc:10.0}") private val minUsdc: BigDecimal,
) : PreflightCheck {
    override val name = "WALLET_HEALTH"

    private val WEI_PER_ETH    = BigDecimal("1e18")
    private val USDC_DECIMALS  = BigDecimal("1000000")

    override fun run(): CheckResult = runCatching {
        val address  = wallet.walletAddress
        val ethWei   = wallet.getEthBalanceRaw(address)
        val ethBal   = BigDecimal(ethWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
        val usdcWei  = wallet.getErc20BalanceRaw(usdcAddress, address)
        val usdcBal  = BigDecimal(usdcWei).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
        val shortAddr = "${address.take(6)}…${address.takeLast(4)}"

        when {
            ethWei == BigInteger.ZERO ->
                CheckResult(name, false, "saldo ETH zero em $address")
            ethBal < minEth ->
                CheckResult(name, true,
                    "$shortAddr | ETH: $ethBal [abaixo da reserva de gas] | USDC: \$$usdcBal")
            usdcBal < minUsdc ->
                CheckResult(name, true,
                    "$shortAddr | ETH: $ethBal | USDC: \$$usdcBal [abaixo do mínimo operacional]")
            else ->
                CheckResult(name, true, "$shortAddr | ETH: $ethBal | USDC: \$$usdcBal")
        }
    }.getOrElse { ex ->
        CheckResult(name, false, ex.message ?: "erro desconhecido")
    }
}
