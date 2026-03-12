package com.uniswap.lab.core.startup.checks

import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.startup.CheckResult
import com.uniswap.lab.core.startup.CheckSeverity
import com.uniswap.lab.core.startup.PreflightCheck
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

@Component
class RpcConnectivityCheck(
    private val poolReader: PoolStateReader,
    private val pairProps:  PairConfigProvider,
) : PreflightCheck {
    override val name = "RPC_CONNECTIVITY"

    override fun run(): CheckResult = runCatching {
        val pair = pairProps.activePairs().firstOrNull()
            ?: return CheckResult(name, false, "nenhum par configurado")
        val price = poolReader.fetchDexPrice(pair)
        if (price == null || price <= BigDecimal.ZERO)
            CheckResult(name, false, "preço DEX indisponível ou zero")
        else
            CheckResult(name, true, "DEX price = \$${price.setScale(2, RoundingMode.HALF_UP)}")
    }.getOrElse { ex ->
        CheckResult(name, false, ex.message ?: "erro desconhecido")
    }
}
