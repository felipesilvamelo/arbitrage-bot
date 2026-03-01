package com.uniswap.lab.core.engine

import com.uniswap.lab.core.models.TradeEvent
import com.uniswap.lab.core.models.TradeMetrics
import com.uniswap.lab.core.models.TradeContext
import com.uniswap.lab.core.models.TradeError
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.core.dashboard.DashboardTUI
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.RawTransactionManager
import org.web3j.tx.gas.StaticGasProvider
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * "Braço" executor do bot — responsabilidade única: execução on-chain.
 *
 * Responsável por:
 *  - Infraestrutura Web3j (simulação, envio, polling de recibo)
 *  - Construção de calldata ABI (PoolKey, SwapParams)
 *  - Leitura de preço DEX via StateView.getSlot0()
 *  - Verificação de saldo pré-trade ([checkTradeBalance])
 *  - Resiliência RPC ([withRetry])
 *
 * Travas de segurança preservadas e imutáveis:
 *  - [MIN_GAS_RESERVE] = 0.01 ETH — reserva absoluta de gás
 *  - Profit Buffer: delegado ao [InventoryService.MIN_NET_PROFIT_USD]
 */
@Service
class ExecutionService(
    private val web3j:         Web3j,
    private val credentials:   Credentials,
    private val inventory:     InventoryService,
    private val priceFeed:     PriceFeed,
    private val metrics:       ArbitrageMetrics,
    private val dashboard:     DashboardTUI,
    private val telegram:      TelegramService,
    private val profileConfig: ArbitrageProfileConfig,
    private val objectMapper:  ObjectMapper,
    private val routerV2Address: String,
) {
    private val log = LoggerFactory.getLogger(ExecutionService::class.java)

    companion object {
        // ── Contracts ──────────────────────────────────────────────────────────
        private const val STATE_VIEW_ADDRESS = "0xa3c0c9b65bad0b08107aa264b0f3db444b867a71"

        // V1 — mantido apenas para diagnóstico (rescueClaims do V1 é impossível via V2,
        // ver comentário em emergencyWithdraw()). NÃO usar em execução.
        private const val ROUTER_V1_ADDRESS = "0x034C97ff2E83165af87b25dEBaD040e917B0964E"

        // ── Tokens (Base mainnet) ───────────────────────────────────────────────
        private const val WETH_ADDRESS = "0x0000000000000000000000000000000000000000"
        private const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"

        // ── Price-query pool (ETH/USDC 0.3%, sem hooks) ───────────────────────
        private const val PRICE_FEE          = 3000
        private const val PRICE_TICK_SPACING = 60
        private const val PRICE_HOOKS        = "0x0000000000000000000000000000000000000000"

        // ── Execution pool (ETH/USDC 0.3%, sem hooks) ─────────────────────────
        private const val EXEC_FEE          = 3000
        private const val EXEC_TICK_SPACING = 60
        private const val EXEC_HOOKS        = "0x0000000000000000000000000000000000000000"

        // ── Network ────────────────────────────────────────────────────────────
        private const val BASE_CHAIN_ID = 8453L
        val GAS_PRICE = BigInteger.valueOf(100_000_000L)   // 0.1 gwei
        val GAS_LIMIT = BigInteger.valueOf(2_000_000L)

        // ── Constants ──────────────────────────────────────────────────────────
        private val WEI_PER_ETH       = BigDecimal("1e18")
        private val USDC_DECIMALS     = BigDecimal("1000000")         // 10^6
        private val TWO_POW_96        = BigDecimal("79228162514264337593543950336")
        private val DECIMAL_ADJUSTMENT = BigDecimal("1000000000000") // 10^12 (18−6 decimais)

        // ── TickMath boundaries ────────────────────────────────────────────────
        private val MIN_SQRT_RATIO_PLUS_ONE  = BigInteger("4295128740")
        private val MAX_SQRT_RATIO_MINUS_ONE = BigInteger("1461446703485210103287273052203988822378723970341")

        // ── Gas Safety Net (absoluto, imutável) ────────────────────────────────
        // Piso de segurança gravado em código — independente da config YAML.
        // checkTradeBalance() bloqueia qualquer SELL que deixaria o saldo abaixo deste valor.
        val MIN_GAS_RESERVE       = BigDecimal("0.01")   // 0.01 ETH — trava absoluta
        private val MIN_ETH_BUFFER = BigDecimal("0.001") // margem adicional sobre o custo de gás

        private val USDC_COST_BUFFER = BigDecimal("1.01") // +1% de margem no custo USDC esperado

        private const val MAX_UINT256 =
            "115792089237316195423570985008687907853269984665640564039457584007913129639935"

        // ── Receipt polling ────────────────────────────────────────────────────
        private const val RECEIPT_MAX_ATTEMPTS  = 15
        private const val RECEIPT_POLL_INTERVAL = 2_000L  // ms
    }

    // ─── RPC resilience ───────────────────────────────────────────────────────

    /**
     * Executa [block] até [maxAttempts] vezes, retornando na primeira bem-sucedida.
     * Só faz retry em caso de exceção (erro de rede / timeout).
     * Retorna null após esgotar as tentativas.
     */
    fun <T> withRetry(label: String, maxAttempts: Int = 3, block: () -> T): T? {
        var lastEx: Exception? = null
        repeat(maxAttempts) { attempt ->
            try { return block() } catch (ex: Exception) {
                lastEx = ex
                if (attempt < maxAttempts - 1) Thread.sleep(200)
            }
        }
        log.warn(
            "[RPC WARNING] Timeout detectado. Tentando reconexão no próximo ciclo... " +
            "(call={} erro={})", label, lastEx?.message
        )
        return null
    }

    // ─── DEX price ────────────────────────────────────────────────────────────

    /**
     * Lê sqrtPriceX96 da pool ETH/USDC via StateView.getSlot0(bytes32 poolId).
     * Lança exceção em falhas de RPC para que [withRetry] possa fazer retry.
     * Retorna null se a pool não estiver inicializada (sem retry).
     */
    fun fetchDexPrice(): BigDecimal? {
        val poolId   = computePoolId(PRICE_FEE, PRICE_TICK_SPACING, PRICE_HOOKS)
        val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

        if (response.hasError())
            throw RuntimeException("StateView.getSlot0 falhou: ${response.error.message}")

        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) {
            log.warn("[DEX] Pool não encontrada ou não inicializada (fee={}, tickSpacing={}).",
                PRICE_FEE, PRICE_TICK_SPACING)
            return null
        }
        val resultBytes  = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val sqrtPriceX96 = BigInteger(1, resultBytes.copyOfRange(0, 32))
        if (sqrtPriceX96 == BigInteger.ZERO) {
            log.warn("[DEX] Pool não inicializada — sqrtPriceX96=0 (fee={}, tickSpacing={}).",
                PRICE_FEE, PRICE_TICK_SPACING)
            return null
        }
        val sqrtRatio = BigDecimal(sqrtPriceX96).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
        val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
        return priceRaw.multiply(DECIMAL_ADJUSTMENT).setScale(2, RoundingMode.HALF_UP)
    }

    // ─── Trade execution ──────────────────────────────────────────────────────

    /**
     * Chama BaseArbitrageRouter.executeArbi(PoolKey, SwapParams) na Base mainnet.
     *
     * @param side             "BUY" ou "SELL"
     * @param amount           Volume em ETH
     * @param dexPrice         Preço DEX atual (USDC/ETH)
     * @param preTradeSnapshot Snapshot do inventário capturado pelo [EthArbEngine]
     *                         ANTES de chamar este método — elimina 2 chamadas RPC extras
     *                         que existiam na versão anterior. Null = calcula on-the-fly (fallback).
     */
    fun executeTrade(
        side:             String,
        amount:           BigDecimal,
        dexPrice:         BigDecimal,
        preTradeSnapshot: InventorySnapshot? = null,
        slippageOverrideBps: Int? = null,
        expectedMetrics:  TradeMetrics? = null,
    ): Boolean {
        val strategySettings = profileConfig.current()

        // ── Patrimônio PRÉ-TRADE (usa snapshot injetado — zero RPCs extras) ────
        val priceSnap = priceFeed.getLatestPrice()
        val totalEthBefore: BigDecimal? = preTradeSnapshot?.totalEth ?: run {
            // Fallback: só executa se o caller não passou o snapshot
            try {
                val ethPre  = inventory.getEthBalance()
                val usdcPre = inventory.getUsdcBalance()
                if (priceSnap != null && priceSnap > BigDecimal.ZERO)
                    ethPre.add(usdcPre.divide(priceSnap, 8, RoundingMode.HALF_UP))
                        .setScale(8, RoundingMode.HALF_UP)
                else null
            } catch (e: Exception) { null }
        }

        val amountWei              = amount.multiply(WEI_PER_ETH).toBigInteger()
        val (currency0, currency1) = sortedTokens()
        val zeroForOne             = side == "SELL"

        // IPoolManager.SwapParams.amountSpecified:
        //   negativo → exactIn  (provê exatamente |amountSpec| do token de entrada)
        //   positivo → exactOut (recebe exatamente amountSpec do token de saída)
        val amountSpec = if (zeroForOne)
            amountWei.negate()                                                     // SELL: exactIn ETH
        else
            amount.multiply(dexPrice).multiply(USDC_DECIMALS).toBigInteger().negate() // BUY: exactIn USDC

        // ── Valida pool de execução ────────────────────────────────────────────
        val execSqrtPrice = fetchExecPoolSqrtPrice()
        if (execSqrtPrice == null) {
            log.warn(
                "TRADE ABORTADO — pool de execução vazia ou não inicializada.\n" +
                "  fee={} tickSpacing={} hooks={}",
                EXEC_FEE, EXEC_TICK_SPACING, EXEC_HOOKS
            )
            return false
        }

        // ── sqrtPriceLimit com slippage configurável (bps) ────────────────────
        val slippageBps = slippageOverrideBps ?: strategySettings.slippageBps
        val sqrtFactor  = computeSqrtSlippageFactor(slippageBps, zeroForOne)
        val sqrtLimit   = if (zeroForOne)
            BigDecimal(execSqrtPrice).multiply(sqrtFactor)
                .setScale(0, RoundingMode.FLOOR).toBigInteger()
                .coerceAtLeast(MIN_SQRT_RATIO_PLUS_ONE)
        else
            BigDecimal(execSqrtPrice).multiply(sqrtFactor)
                .setScale(0, RoundingMode.CEILING).toBigInteger()
                .coerceAtMost(MAX_SQRT_RATIO_MINUS_ONE)

        // ── ABI: executeArbi((address,address,uint24,int24,address),(bool,int256,uint160)) ─
        val selector         = Hash.sha3(
            "executeArbi((address,address,uint24,int24,address),(bool,int256,uint160))".toByteArray()
        ).copyOf(4)
        val execPoolKeyBytes = buildPoolKeyBytes(currency0, currency1, EXEC_FEE, EXEC_TICK_SPACING, EXEC_HOOKS)
        val calldata         = "0x" + (selector
            + execPoolKeyBytes                                        // 160 bytes
            + buildSwapParamBytes(zeroForOne, amountSpec, sqrtLimit) //  96 bytes
        ).joinToString("") { "%02x".format(it) }

        // SELL: ETH enviado como `value` para que o Router liquide a dívida com o PoolManager
        // BUY: nenhum ETH nativo — dívida USDC liquidada via ERC-20
        val txValue = if (zeroForOne) amountWei else BigInteger.ZERO
        check(if (zeroForOne) txValue == amountWei else txValue == BigInteger.ZERO) {
            "txValue inconsistente: side=${if (zeroForOne) "SELL" else "BUY"} txValue=$txValue amountWei=$amountWei"
        }

        val txManager   = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val gasProvider = StaticGasProvider(GAS_PRICE, GAS_LIMIT)

        // ── Simulação local (eth_call) ─────────────────────────────────────────
        log.info("[SIMULATION] amountSpec absoluto: {} wei (side={})", amountSpec.abs(), side)

        // Inclui o value correto: sem o ETH, o PoolManager rejeitaria o settle e a sim reverteria.
        val simTx     = Transaction.createFunctionCallTransaction(
            credentials.address, null,
            gasProvider.gasPrice, gasProvider.gasLimit,
            routerV2Address, txValue, calldata
        )
        val simResult = web3j.ethCall(simTx, DefaultBlockParameterName.LATEST).send()
        if (simResult.hasError() || isRevertData(simResult.value)) {
            val reason = if (simResult.hasError()) simResult.error.message
                         else decodeRevertReason(simResult.value)

            val revertEvent = TradeEvent(
                event = "TRADE_REVERT",
                stage = "SIMULATION",
                pair = "ETH/USDC",
                side = side,
                sizeEth = amount.toPlainString(),
                context = TradeContext(
                    wallet = credentials.address,
                    ethBalanceBefore = inventory.cachedEthBalance.toPlainString(),
                    usdcBalanceBefore = inventory.cachedUsdcBalance.toPlainString(),
                    usdcAllowance = getTokenAllowance(USDC_ADDRESS, routerV2Address).toString(),
                    dexPrice = dexPrice.toPlainString(),
                    sqrtPriceX96 = execSqrtPrice.toString(),
                    sqrtLimit = sqrtLimit.toString(),
                    poolFee = EXEC_FEE,
                    poolTickSpacing = EXEC_TICK_SPACING
                ),
                error = TradeError(
                    reason = reason,
                    rawData = if (isRevertData(simResult.value)) simResult.value else null
                )
            )

            log.warn(objectMapper.writeValueAsString(revertEvent))
            return false
        }

        val response = txManager.sendTransaction(
            gasProvider.gasPrice, gasProvider.gasLimit,
            routerV2Address, calldata, txValue
        )
        val txHash = response.transactionHash
        if (txHash == null) {
            val failEvent = TradeEvent(
                event = "TRADE_REVERT",
                stage = "DISPATCH",
                pair = "ETH/USDC",
                side = side,
                sizeEth = amount.toPlainString(),
                error = TradeError(reason = response.error?.message ?: "No txHash")
            )
            log.error(objectMapper.writeValueAsString(failEvent))
            return false
        }

        val dispatchEvent = TradeEvent(
            event = "TRADE_DISPATCHED",
            stage = "EXECUTION",
            pair = "ETH/USDC",
            side = side,
            sizeEth = amount.toPlainString(),
            metrics = expectedMetrics?.copy(txHash = txHash)
        )
        log.info(objectMapper.writeValueAsString(dispatchEvent))

        // ── Polling de recibo: aguarda até 30 s (15 tentativas × 2 s) ──────────
        val receipt: TransactionReceipt? = pollReceipt(txHash)

        if (receipt != null) {
            if (receipt.status == "0x0") {
                val revertReason = fetchRevertReason(txHash)
                val revertEvent = TradeEvent(
                    event = "TRADE_REVERT",
                    stage = "EXECUTION",
                    pair = "ETH/USDC",
                    side = side,
                    sizeEth = amount.toPlainString(),
                    metrics = expectedMetrics?.copy(txHash = txHash) ?: TradeMetrics(
                        grossProfitUsd = "0", gasCostUsd = "0", netProfitUsd = "0", latencyMs = 0,
                        txHash = txHash
                    ),
                    context = TradeContext(
                        wallet = credentials.address,
                        ethBalanceBefore = inventory.cachedEthBalance.toPlainString(),
                        usdcBalanceBefore = inventory.cachedUsdcBalance.toPlainString(),
                        usdcAllowance = getTokenAllowance(USDC_ADDRESS, routerV2Address).toString(),
                        dexPrice = dexPrice.toPlainString(),
                        sqrtPriceX96 = execSqrtPrice.toString(),
                        sqrtLimit = sqrtLimit.toString(),
                        poolFee = EXEC_FEE,
                        poolTickSpacing = EXEC_TICK_SPACING
                    ),
                    error = TradeError(
                        reason = revertReason,
                        gasUsed = receipt.gasUsed.toLong()
                    )
                )
                log.error(objectMapper.writeValueAsString(revertEvent))
                return false
            } else {
                // ── Force Refresh: lê ETH + USDC do mesmo ciclo RPC e popula o cache ──
                // O Dashboard.render() que vem a seguir lê desse cache, garantindo que
                // Patrimônio Atual = ETH_novo + (USDC_novo / CEX_price) sejam consistentes.
                //
                // Nota de arquitectura: poolManager.take(currency, payer, amount) envia os
                // fundos DIRECTAMENTE para a EOA (payer = msg.sender do executeArbi).
                // O Router é stateless em condições normais — qualquer saldo residual
                // indica um settle/take mismatch e deve ser resgatado via requestEmergencyWithdraw().
                val refreshed = inventory.refreshBalances()
                val ethBal    = inventory.cachedEthBalance.setScale(6, RoundingMode.HALF_UP)
                val usdcBal   = inventory.cachedUsdcBalance.setScale(2, RoundingMode.HALF_UP)
                val priceNow  = refreshed?.cexPrice ?: priceFeed.getLatestPrice()

                // ── Guarda de capital retido: snapshots consideram apenas a EOA ──────
                // Se houver USDC preso no Router, o patrimônio calculado abaixo estará
                // subestimado. O aviso indica ao operador que deve chamar requestEmergencyWithdraw().
                val routerUsdcWei = getErc20Balance(USDC_ADDRESS, routerV2Address)
                if (routerUsdcWei > BigInteger.ZERO) {
                    val stuck = BigDecimal(routerUsdcWei).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
                    log.warn(
                        "[ROUTER TRAP] {} USDC retidos no Router V2 ({}) após o trade {}. " +
                        "Patrimônio pós-trade pode estar subestimado. " +
                        "Chame emergencyWithdraw() para recuperar.",
                        stuck.toPlainString(), routerV2Address, txHash,
                    )
                }

                val (deltaEth, totalEthNow) =
                    if (totalEthBefore != null && priceNow != null && priceNow > BigDecimal.ZERO) {
                        // totalEthAfter = ETH_cached + (USDC_cached / preço)
                        // Ambos os saldos vêm do mesmo refreshBalances() — sem inconsistência
                        val totalEthAfter = ethBal
                            .add(usdcBal.divide(priceNow, 8, RoundingMode.HALF_UP))
                            .setScale(8, RoundingMode.HALF_UP)
                        val delta = totalEthAfter.subtract(totalEthBefore).setScale(8, RoundingMode.HALF_UP)
                        delta to totalEthAfter
                    } else {
                        BigDecimal.ZERO to ethBal
                    }

                val successEvent = TradeEvent(
                    event = "TRADE_SUCCESS",
                    stage = "EXECUTION",
                    pair = "ETH/USDC",
                    side = side,
                    sizeEth = amount.toPlainString(),
                    metrics = expectedMetrics?.copy(txHash = txHash) ?: TradeMetrics(
                        grossProfitUsd = "0",
                        gasCostUsd = "0",
                        netProfitUsd = "0",
                        latencyMs = 0,
                        txHash = txHash
                    ),
                    context = TradeContext(
                        wallet = credentials.address,
                        ethBalanceBefore = ethBal.toPlainString(), // actually after
                        usdcBalanceBefore = usdcBal.toPlainString(), // actually after
                        usdcAllowance = "0",
                        dexPrice = priceNow?.toPlainString() ?: dexPrice.toPlainString(),
                        poolFee = EXEC_FEE,
                        poolTickSpacing = EXEC_TICK_SPACING
                    )
                )
                log.info(objectMapper.writeValueAsString(successEvent))

                // render() lê inventory.cachedEthBalance / cachedUsdcBalance → já atualizados acima
                dashboard.render()
                telegram.sendTradeNotification(
                    side     = side,
                    amount   = amount,
                    deltaEth = deltaEth,
                    totalEth = totalEthNow,
                    txHash   = txHash,
                )
                return true
            }
        } else {
            log.warn(
                "TRADE SEM RECIBO APÓS 30s  txHash={} — transação pode estar pendente ou descartada pela rede",
                txHash
            )
            return false
        }
    }

    private fun pollReceipt(txHash: String): TransactionReceipt? {
        for (attempt in 1..RECEIPT_MAX_ATTEMPTS) {
            val opt = web3j.ethGetTransactionReceipt(txHash).send().transactionReceipt
            if (opt.isPresent) return opt.get()
            log.debug(
                "TRADE AGUARDANDO RECIBO  txHash={}  tentativa={}/{}",
                txHash, attempt, RECEIPT_MAX_ATTEMPTS
            )
            if (attempt < RECEIPT_MAX_ATTEMPTS) Thread.sleep(RECEIPT_POLL_INTERVAL)
        }
        return null
    }

    // ─── Trade balance pre-check ──────────────────────────────────────────────

    /**
     * Verifica saldo e aprovação pré-trade.
     *
     * Recebe [ethBalance] e [preloadedUsdc] (já lidos por [EthArbEngine]) para
     * evitar chamadas RPC redundantes no hot-path.
     *
     * Travas preservadas:
     *  - SELL: [MIN_GAS_RESERVE] = 0.01 ETH — saldo pós-trade nunca cai abaixo disso.
     *  - BUY : verifica allowance USDC e reserva ETH para gás.
     */
    fun checkTradeBalance(
        side:          String,
        amount:        BigDecimal,
        dexPrice:      BigDecimal,
        ethBalance:    BigDecimal,
        preloadedUsdc: BigDecimal? = null,  // BUY: evita RPC extra; SELL: ignorado
    ): Boolean {
        return try {
            val gasCostEth = BigDecimal(GAS_LIMIT.multiply(GAS_PRICE))
                .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            val ethReserve = gasCostEth.add(MIN_ETH_BUFFER)

            if (side == "SELL") {
                // ── Input: ETH nativo — verifica trade + gás + reserva ──────────
                val totalRequired = amount.add(ethReserve)
                if (ethBalance < totalRequired) {
                    log.warn(
                        "SKIP  ETH insuficiente para SELL: {} ETH < {} ETH " +
                        "(trade={} + gás={} + reserva={})",
                        ethBalance.setScale(6, RoundingMode.HALF_UP),
                        totalRequired.setScale(6, RoundingMode.HALF_UP),
                        amount.toPlainString(),
                        gasCostEth.setScale(6, RoundingMode.HALF_UP),
                        MIN_ETH_BUFFER
                    )
                    return false
                }
                // ── Trava absoluta de reserva mínima de gás (imutável) ──────────
                val postTradeEth = ethBalance.subtract(amount).subtract(gasCostEth)
                if (postTradeEth < MIN_GAS_RESERVE) {
                    log.warn(
                        "[GAS RESERVE] SELL bloqueado — saldo pós-trade estimado ({} ETH) " +
                        "ficaria abaixo da reserva mínima absoluta ({} ETH). " +
                        "Trade={} ETH  Gás≈{} ETH  Saldo atual={} ETH",
                        postTradeEth.setScale(6, RoundingMode.HALF_UP),
                        MIN_GAS_RESERVE,
                        amount.setScale(6, RoundingMode.HALF_UP),
                        gasCostEth.setScale(6, RoundingMode.HALF_UP),
                        ethBalance.setScale(6, RoundingMode.HALF_UP)
                    )
                    return false
                }
            } else {
                // ── Input: USDC (ERC-20, 6 decimais) ────────────────────────────
                val requiredUsdc    = amount.multiply(dexPrice).multiply(USDC_COST_BUFFER)
                    .setScale(2, RoundingMode.UP)
                val requiredUsdcRaw = requiredUsdc.multiply(USDC_DECIMALS).toBigInteger()

                val usdcBalance = preloadedUsdc ?: inventory.getUsdcBalance()
                if (usdcBalance < requiredUsdc) {
                    metrics.recordUsdcSkip(requiredUsdc)
                    log.warn(
                        "SKIP  saldo USDC insuficiente para BUY: precisa de {} USDC, saldo atual: {} USDC",
                        requiredUsdc.toPlainString(),
                        usdcBalance.setScale(2, RoundingMode.HALF_UP)
                    )
                    return false
                }
                val allowance = getTokenAllowance(USDC_ADDRESS, routerV2Address)
                if (allowance < requiredUsdcRaw) {
                    log.warn(
                        "SKIP  USDC sem aprovação para o Router V2.\n" +
                        "  Allowance: {} USDC | Necessário: {} USDC\n" +
                        "  Execute: cast send {} 'approve(address,uint256)' {} {} --rpc-url \$RPC",
                        BigDecimal(allowance).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP),
                        requiredUsdc.toPlainString(),
                        USDC_ADDRESS, routerV2Address, MAX_UINT256
                    )
                    return false
                }
                if (ethBalance < ethReserve) {
                    log.warn(
                        "SKIP  ETH nativo insuficiente para gás: {} ETH < {} ETH (gás={} + reserva={})",
                        ethBalance.setScale(6, RoundingMode.HALF_UP),
                        ethReserve.setScale(6, RoundingMode.HALF_UP),
                        gasCostEth.setScale(6, RoundingMode.HALF_UP),
                        MIN_ETH_BUFFER
                    )
                    return false
                }
            }
            true
        } catch (ex: Exception) {
            log.error("Erro ao verificar saldo pré-trade: {}", ex.message)
            false
        }
    }

    // ─── Approval management ──────────────────────────────────────────────────

    /**
     * Verifica e garante allowance MAX_UINT256 para todos os tokens da WATCHLIST
     * no Router V2. Envia `approve` automaticamente se o saldo for insuficiente.
     *
     * Tokens verificados: USDC · cbETH · AERO · DEGEN · VIRTUAL (Base mainnet).
     *
     * Quando invocar:
     *  - Uma vez após cada deploy do Router V2 (antes de iniciar trades)
     *  - No startup do bot (verificação não-destrutiva se já aprovado)
     *  - Quando o log "SKIP USDC sem aprovação para o Router V2" aparecer
     */
    fun ensureApprovals() {
        data class TokenInfo(val name: String, val address: String)

        val tokens = listOf(
            TokenInfo("USDC",    "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"),
            TokenInfo("cbETH",   "0x2Ae3F1Ec7F1F5012CFEab0185df7aa3cf0352119"),
            TokenInfo("AERO",    "0x94018130D51443c2237Ff01191aBD069Df8f766E"),
            TokenInfo("DEGEN",   "0x4edbc967E819Ce933d27680ee9f02302324e037E"),
            TokenInfo("VIRTUAL", "0x0b3e32845582222397108a4ec5b8103c127c83a4"),
        )

        val maxUint256 = BigInteger(MAX_UINT256)
        // Reapprova se allowance < 50% do max — evita re-approves constantes
        val threshold  = maxUint256.divide(BigInteger.TWO)
        val txManager  = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)

        log.info("[APPROVALS] Verificando allowances → Router V2 ({})", routerV2Address)

        // ABI: approve(address spender, uint256 amount) selector
        val approveSel  = Hash.sha3("approve(address,uint256)".toByteArray()).copyOf(4)
        val spenderPad  = routerV2Address.removePrefix("0x").lowercase().padStart(64, '0')
        val amountPad   = maxUint256.toString(16).padStart(64, '0')
        val approveData = "0x" + approveSel.joinToString("") { "%02x".format(it) } + spenderPad + amountPad

        for (token in tokens) {
            val allowance = getTokenAllowance(token.address, routerV2Address)
            if (allowance >= threshold) {
                log.info("[APPROVALS] {} OK — allowance={}", token.name, allowance)
                continue
            }

            log.warn(
                "[APPROVALS] {} allowance insuficiente ({} wei) — enviando approve(MAX_UINT256)...\n" +
                "  Equivalente manual: cast send {} 'approve(address,uint256)' {} {} --rpc-url \$RPC",
                token.name, allowance, token.address, routerV2Address, MAX_UINT256,
            )

            val resp = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, token.address, approveData, BigInteger.ZERO)
            if (resp.transactionHash != null) {
                log.info("[APPROVALS] {} approve enviado: txHash={}", token.name, resp.transactionHash)
            } else {
                log.error("[APPROVALS] {} FALHA no approve: {}", token.name, resp.error?.message)
            }
        }

        log.info("[APPROVALS] Verificação concluída.")
    }

    // ─── Emergency token recovery ─────────────────────────────────────────────

    /**
     * Resgata um token ERC-20 específico retido no Router V2.
     * Chama `withdrawERC20(address,uint256)` do ArbitrageRouterV2.
     * Para resgate completo (USDC + ETH) prefira [emergencyWithdraw].
     */
    fun requestEmergencyWithdraw(tokenAddress: String) {
        val routerBalance = getErc20Balance(tokenAddress, routerV2Address)
        if (routerBalance == BigInteger.ZERO) {
            log.info("[EMERGENCY] Router V2 sem saldo retido para {} — nada a resgatar.", tokenAddress)
            return
        }
        val decimals     = if (tokenAddress.equals(USDC_ADDRESS, ignoreCase = true)) USDC_DECIMALS else WEI_PER_ETH
        val humanBalance = BigDecimal(routerBalance).divide(decimals, 6, RoundingMode.HALF_UP)
        log.warn("[EMERGENCY] Iniciando resgate ERC-20: {} retidos em {}.", humanBalance.toPlainString(), tokenAddress)

        // ABI-encode: withdrawERC20(address token, uint256 amount)  ← novo selector V2
        val selector  = Hash.sha3("withdrawERC20(address,uint256)".toByteArray()).copyOf(4)
        val tokenPad  = tokenAddress.removePrefix("0x").lowercase().padStart(64, '0')
        val amountPad = routerBalance.toString(16).padStart(64, '0')
        val calldata  = "0x" + selector.joinToString("") { "%02x".format(it) } + tokenPad + amountPad

        val txManager = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val response  = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
        if (response.transactionHash != null) {
            log.info("[EMERGENCY] withdrawERC20 enviado: txHash={} | raw={} | token={}",
                response.transactionHash, routerBalance.toString(), tokenAddress)
        } else {
            log.error("[EMERGENCY] Falha ao enviar withdrawERC20: {}", response.error?.message)
        }
    }

    /**
     * Resgate completo do Router V2: USDC (via `withdrawERC20`) + ETH nativo (via `withdrawETH`).
     *
     * Disparo manual quando o log [ROUTER TRAP] aparecer ou como rotina de manutenção.
     * Ambas as funções no contrato são protegidas por `onlyOwner` — apenas [credentials] pode executar.
     *
     * Nota sobre o Router V1 ([ROUTER_V1_ADDRESS]):
     *   Créditos ERC-6909 associados ao endereço do V1 NO PoolManager são irrecuperáveis via V2.
     *   Apenas um contrato com o endereço V1 pode abrir um `unlock` e chamar `take()` para si mesmo.
     *   Se V1 tiver créditos, a única opção é re-deployar código com função de resgate no mesmo
     *   endereço — o que é impossível para contratos não-proxy. Confirme via Basescan:
     *   `StateView.getPositionInfo()` ou leia `PoolManager.balanceOf(ROUTER_V1_ADDRESS, currencyId)`.
     */
    fun emergencyWithdraw() {
        val txManager = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)

        // ── USDC ──────────────────────────────────────────────────────────────
        val usdcBalance = getErc20Balance(USDC_ADDRESS, routerV2Address)
        if (usdcBalance > BigInteger.ZERO) {
            val human = BigDecimal(usdcBalance).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
            log.warn("[EMERGENCY] Resgatando {} USDC do Router V2...", human.toPlainString())
            val sel      = Hash.sha3("withdrawERC20(address,uint256)".toByteArray()).copyOf(4)
            val tokPad   = USDC_ADDRESS.removePrefix("0x").lowercase().padStart(64, '0')
            val amtPad   = usdcBalance.toString(16).padStart(64, '0')
            val calldata = "0x" + sel.joinToString("") { "%02x".format(it) } + tokPad + amtPad
            val resp     = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
            if (resp.transactionHash != null)
                log.info("[EMERGENCY] withdrawERC20(USDC) txHash={}", resp.transactionHash)
            else
                log.error("[EMERGENCY] Falha withdrawERC20(USDC): {}", resp.error?.message)
        } else {
            log.info("[EMERGENCY] Router V2 sem USDC retido.")
        }

        // ── ETH nativo ────────────────────────────────────────────────────────
        val ethBalanceWei = web3j.ethGetBalance(routerV2Address, DefaultBlockParameterName.LATEST)
            .send().balance
        if (ethBalanceWei > BigInteger.ZERO) {
            val human = BigDecimal(ethBalanceWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
            log.warn("[EMERGENCY] Resgatando {} ETH do Router V2...", human.toPlainString())
            val sel      = Hash.sha3("withdrawETH()".toByteArray()).copyOf(4)
            val calldata = "0x" + sel.joinToString("") { "%02x".format(it) }
            val resp     = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
            if (resp.transactionHash != null)
                log.info("[EMERGENCY] withdrawETH() txHash={}", resp.transactionHash)
            else
                log.error("[EMERGENCY] Falha withdrawETH(): {}", resp.error?.message)
        } else {
            log.info("[EMERGENCY] Router V2 sem ETH nativo retido.")
        }
    }

    // ─── Startup routine ──────────────────────────────────────────────────────

    /**
     * Rotina de inicialização executada no startup, antes do loop de arbitragem.
     *
     * Fase 1 — Auto-Approve: para cada token em [watchlistTokens] + USDC, verifica a allowance
     * do routerV2Address. Se for menor que metade do MAX_UINT256, envia approve(MAX_UINT256)
     * e aguarda confirmação on-chain (até 30 s de polling).
     *
     * Fase 2 — Auto-Rescue: lê o saldo de USDC e ETH no endereço do routerV2Address.
     * Se maior que zero, executa withdrawERC20(USDC) e/ou withdrawETH() com polling de recibo.
     *
     * @param watchlistTokens Lista de (ticker, endereço ERC-20) vinda do [WatchlistMonitor.WATCHLIST].
     * @return true se todas as aprovações foram confirmadas; false em caso de falha crítica
     *         que deve bloquear o loop de arbitragem.
     */
    fun initializeStartupRoutine(watchlistTokens: List<Pair<String, String>>): Boolean {
        log.info("[STARTUP] ════════════════════════════════════════════════════")
        log.info("[STARTUP] Iniciando rotina de segurança pré-operação...")
        log.info("[STARTUP] ════════════════════════════════════════════════════")

        val maxUint256 = BigInteger(MAX_UINT256)
        val threshold  = maxUint256.divide(BigInteger.TWO)  // re-aprova apenas se < 50% do max
        val txManager  = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)

        // USDC é sempre incluído como primeiro token (principal ativo de trading)
        val tokens = buildList {
            add("USDC" to USDC_ADDRESS)
            addAll(watchlistTokens)
        }

        // ABI: approve(address spender, uint256 amount)
        val approveSel  = Hash.sha3("approve(address,uint256)".toByteArray()).copyOf(4)
        val spenderPad  = routerV2Address.removePrefix("0x").lowercase().padStart(64, '0')
        val amountPad   = maxUint256.toString(16).padStart(64, '0')
        val approveData = "0x" + approveSel.joinToString("") { "%02x".format(it) } + spenderPad + amountPad

        var allApproved = true

        // ── Fase 1: Auto-Approve ───────────────────────────────────────────────
        log.info("[STARTUP] Fase 1/2 — Verificando allowances para {} tokens...", tokens.size)

        for ((name, address) in tokens) {
            val allowance = try {
                getTokenAllowance(address, routerV2Address)
            } catch (ex: Exception) {
                log.error("[STARTUP] Erro ao verificar allowance de {}: {}", name, ex.message)
                allApproved = false
                continue
            }

            if (allowance >= threshold) {
                log.info("[STARTUP] {} — allowance OK ({})", name, allowance)
                continue
            }

            log.info("[STARTUP] {} — allowance insuficiente ({} wei). Enviando approve(MAX_UINT256)...", name, allowance)

            val resp = try {
                txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, address, approveData, BigInteger.ZERO)
            } catch (ex: Exception) {
                log.error("[STARTUP] Erro ao enviar approve para {}: {}", name, ex.message)
                allApproved = false
                continue
            }

            val txHash = resp.transactionHash
            if (txHash == null) {
                log.error("[STARTUP] {} — approve falhou (sem txHash): {}", name, resp.error?.message)
                allApproved = false
                continue
            }

            val receipt = pollReceipt(txHash)
            when {
                receipt == null         -> log.warn("[STARTUP] {} — approve sem confirmação em 30s (txHash={})", name, txHash)
                receipt.status == "0x0" -> {
                    log.error("[STARTUP] {} — approve reverteu na chain (txHash={})", name, txHash)
                    allApproved = false
                }
                else -> log.info("[STARTUP] Token {} aprovado com sucesso (txHash={})", name, txHash)
            }
        }

        // ── Fase 2: Auto-Rescue ────────────────────────────────────────────────
        log.info("[STARTUP] Fase 2/2 — Verificando fundos retidos no Router V2 ({})...", routerV2Address)

        // USDC retido no Router
        val routerUsdcWei = try {
            getErc20Balance(USDC_ADDRESS, routerV2Address)
        } catch (ex: Exception) {
            log.warn("[STARTUP] Erro ao verificar saldo USDC no Router V2: {}", ex.message)
            BigInteger.ZERO
        }

        val MIN_USDC_RESCUE_WEI = BigInteger.valueOf(1_000_000L) // 1.00 USDC (6 decimais)

        if (routerUsdcWei >= MIN_USDC_RESCUE_WEI) {
            val humanUsdc = BigDecimal(routerUsdcWei).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
            log.warn("[STARTUP] {} USDC retidos no Router V2 — iniciando resgate...", humanUsdc)
            val sel      = Hash.sha3("withdrawERC20(address,uint256)".toByteArray()).copyOf(4)
            val tokPad   = USDC_ADDRESS.removePrefix("0x").lowercase().padStart(64, '0')
            val amtPad   = routerUsdcWei.toString(16).padStart(64, '0')
            val calldata = "0x" + sel.joinToString("") { "%02x".format(it) } + tokPad + amtPad
            val resp     = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
            val txHash   = resp.transactionHash
            if (txHash != null) {
                val receipt = pollReceipt(txHash)
                if (receipt != null && receipt.status != "0x0")
                    log.info("[STARTUP] Resgate de emergência realizado: {} USDC recuperados (txHash={})", humanUsdc, txHash)
                else
                    log.error("[STARTUP] Resgate USDC falhou ou reverteu (txHash={})", txHash)
            } else {
                log.error("[STARTUP] Falha ao enviar withdrawERC20(USDC): {}", resp.error?.message)
            }
        } else if (routerUsdcWei > BigInteger.ZERO) {
            val dustUsdc = BigDecimal(routerUsdcWei).divide(USDC_DECIMALS, 6, RoundingMode.HALF_UP)
            log.info("[STARTUP] Saldo de USDC ignorado por ser inferior a \$1.00 ({} USDC — poeira).", dustUsdc.toPlainString())
        } else {
            log.info("[STARTUP] Router V2 sem USDC retido — OK")
        }

        // ETH nativo retido no Router
        val routerEthWei = try {
            web3j.ethGetBalance(routerV2Address, DefaultBlockParameterName.LATEST).send().balance
        } catch (ex: Exception) {
            log.warn("[STARTUP] Erro ao verificar saldo ETH no Router V2: {}", ex.message)
            BigInteger.ZERO
        }

        if (routerEthWei > BigInteger.ZERO) {
            val humanEth = BigDecimal(routerEthWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
            log.warn("[STARTUP] {} ETH retidos no Router V2 — iniciando resgate...", humanEth)
            val sel      = Hash.sha3("withdrawETH()".toByteArray()).copyOf(4)
            val calldata = "0x" + sel.joinToString("") { "%02x".format(it) }
            val resp     = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
            val txHash   = resp.transactionHash
            if (txHash != null) {
                val receipt = pollReceipt(txHash)
                if (receipt != null && receipt.status != "0x0")
                    log.info("[STARTUP] Resgate de emergência realizado: {} ETH recuperados (txHash={})", humanEth, txHash)
                else
                    log.error("[STARTUP] Resgate ETH falhou ou reverteu (txHash={})", txHash)
            } else {
                log.error("[STARTUP] Falha ao enviar withdrawETH(): {}", resp.error?.message)
            }
        } else {
            log.info("[STARTUP] Router V2 sem ETH retido — OK")
        }

        // ── Resultado ──────────────────────────────────────────────────────────
        if (allApproved) {
            log.info("[STARTUP] ✓ Rotina concluída com sucesso — loop de arbitragem liberado.")
        } else {
            log.error("[STARTUP] ✗ Falha na rotina de inicialização — loop de arbitragem BLOQUEADO.")
        }
        return allApproved
    }

    // ─── ABI / encoding helpers ───────────────────────────────────────────────

    private fun computePoolId(fee: Int, tickSpacing: Int, hooksAddress: String): ByteArray {
        val (c0, c1) = sortedTokens()
        return Hash.sha3(buildPoolKeyBytes(c0, c1, fee, tickSpacing, hooksAddress))
    }

    private fun sortedTokens(): Pair<String, String> =
        if (WETH_ADDRESS.lowercase() < USDC_ADDRESS.lowercase()) WETH_ADDRESS to USDC_ADDRESS
        else USDC_ADDRESS to WETH_ADDRESS

    /**
     * ABI-encodes PoolKey como 160 bytes (5 slots de 32 bytes cada).
     * Cada campo é right-aligned conforme o padrão ABI do Solidity.
     */
    private fun buildPoolKeyBytes(
        currency0:    String,
        currency1:    String,
        fee:          Int,
        tickSpacing:  Int,
        hooksAddress: String,
    ): ByteArray {
        val buf = ByteArray(160)
        fun writeAddress(hex: String, offset: Int) {
            hex.removePrefix("0x").lowercase().padStart(40, '0')
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                .copyInto(buf, offset + 12)  // 20-byte address right-aligned em slot de 32
        }
        fun writeUint(value: Long, offset: Int) {
            var v = value
            for (i in 31 downTo 0) {
                buf[offset + i] = (v and 0xFF).toByte()
                v = v ushr 8
                if (v == 0L) break
            }
        }
        writeAddress(currency0,          0)
        writeAddress(currency1,         32)
        writeUint(fee.toLong(),          64)
        writeUint(tickSpacing.toLong(),  96)
        writeAddress(hooksAddress,      128)
        return buf
    }

    /**
     * ABI-encodes SwapParams como 96 bytes:
     *   slot 0 (bytes  0–31): bool zeroForOne
     *   slot 1 (bytes 32–63): int256 amountSpecified (two's complement, sign-extended)
     *   slot 2 (bytes 64–95): uint160 sqrtPriceLimitX96
     */
    private fun buildSwapParamBytes(
        zeroForOne:      Boolean,
        amountSpecified: BigInteger,
        sqrtPriceLimit:  BigInteger,
    ): ByteArray {
        val buf = ByteArray(96)
        buf[31] = if (zeroForOne) 1 else 0
        val amtRaw   = amountSpecified.toByteArray()
        val signFill = if (amountSpecified.signum() < 0) 0xFF.toByte() else 0.toByte()
        for (i in 32 until 64) buf[i] = signFill
        val amtLen = minOf(amtRaw.size, 32)
        amtRaw.copyInto(buf, 64 - amtLen, maxOf(0, amtRaw.size - 32), amtRaw.size)
        val limRaw = sqrtPriceLimit.toByteArray()
            .let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val limLen = minOf(limRaw.size, 20)
        limRaw.copyInto(buf, 96 - limLen, limRaw.size - limLen, limRaw.size)
        return buf
    }

    /**
     * Constrói o fator de ajuste de sqrtPriceX96 a partir de um valor de slippage
     * em basis points (bps). Para SELL (zeroForOne=true) aplica (1 − s) e para
     * BUY (zeroForOne=false) aplica (1 + s), onde s = bps / 10_000, aproximando
     * a raiz quadrada via Double.
     */
    private fun computeSqrtSlippageFactor(slippageBps: Int, zeroForOne: Boolean): BigDecimal {
        if (slippageBps <= 0) return BigDecimal.ONE
        val s      = slippageBps.toDouble() / 10_000.0
        val factor = if (zeroForOne) 1.0 - s else 1.0 + s
        val sqrt   = kotlin.math.sqrt(factor)
        return BigDecimal.valueOf(sqrt)
    }

    private fun fetchExecPoolSqrtPrice(): BigInteger? {
        return try {
            val poolId   = computePoolId(EXEC_FEE, EXEC_TICK_SPACING, EXEC_HOOKS)
            val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
            val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
            val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
            val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

            if (response.hasError()) {
                log.warn("[EXEC POOL] getSlot0 falhou: {}", response.error.message)
                return null
            }
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) {
                log.warn("[EXEC POOL] Pool não encontrada — fee={} tickSpacing={} hooks={}",
                    EXEC_FEE, EXEC_TICK_SPACING, EXEC_HOOKS)
                return null
            }
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val sqrt  = BigInteger(1, bytes.copyOfRange(0, 32))
            if (sqrt == BigInteger.ZERO) {
                log.warn("[EXEC POOL] Pool não inicializada — sqrtPriceX96=0 " +
                         "(fee={} tickSpacing={} hooks={})", EXEC_FEE, EXEC_TICK_SPACING, EXEC_HOOKS)
                return null
            }
            sqrt
        } catch (ex: Exception) {
            log.error("[EXEC POOL] Erro ao consultar pool de execução: {}", ex.message)
            null
        }
    }

    // ─── Revert reason helpers ────────────────────────────────────────────────

    private fun fetchRevertReason(txHash: String): String {
        return try {
            val tx = web3j.ethGetTransactionByHash(txHash).send().transaction.orElse(null)
                ?: return "(transação não encontrada)"
            val callTx = Transaction.createEthCallTransaction(tx.from, tx.to, tx.input)
            val resp   = web3j.ethCall(callTx, DefaultBlockParameterName.LATEST).send()
            when {
                resp.hasError()          -> resp.error?.message ?: "(erro RPC sem mensagem)"
                isRevertData(resp.value) -> decodeRevertReason(resp.value)
                else                     -> "(sem dados de revert — talvez revert() sem mensagem)"
            }
        } catch (ex: Exception) {
            "(erro ao buscar motivo: ${ex.message})"
        }
    }

    private fun isRevertData(hex: String?): Boolean {
        val data = (hex ?: "").removePrefix("0x")
        return data.startsWith("08c379a0") || data.startsWith("4e487b71")
    }

    /**
     * Decodifica dados de revert ABI-codificados:
     *   Error(string)  → selector 0x08c379a0
     *   Panic(uint256) → selector 0x4e487b71
     */
    private fun decodeRevertReason(hex: String?): String {
        val data = (hex ?: "").removePrefix("0x")
        return when {
            data.startsWith("08c379a0") -> {
                if (data.length < 8 + 64 + 64) return "Error(dados incompletos)"
                try {
                    val strLen = data.substring(8 + 64, 8 + 128).toLong(16).toInt()
                    val strHex = data.substring(8 + 128, minOf(8 + 128 + strLen * 2, data.length))
                    val msg    = strHex.chunked(2).map { it.toInt(16).toChar() }.joinToString("")
                    "Error(\"$msg\")"
                } catch (e: Exception) { "Error(decode falhou)" }
            }
            data.startsWith("4e487b71") -> {
                if (data.length < 72) return "Panic(código desconhecido)"
                "Panic(0x${data.substring(8, 72).toLong(16).toString(16)})"
            }
            else -> {
                if (data.isEmpty()) return "(sem dados)"
                try {
                    // Try to interpret as plain hex string just in case RPC returned raw bytes of a string
                    val str = data.chunked(2).map { it.toInt(16).toChar() }.joinToString("").filter { !it.isISOControl() }
                    if (str.isNotBlank()) return "Unknown/RawString(\"$str\")"
                } catch (e: Exception) {}
                "0x${data.take(64)}…"
            }
        }
    }

    /** Lê o saldo ERC-20 de [walletAddress] para o token [tokenAddress] via balanceOf(). */
    private fun getErc20Balance(tokenAddress: String, walletAddress: String): BigInteger {
        val selector = Hash.sha3("balanceOf(address)".toByteArray()).copyOf(4)
        val ownerPad = walletAddress.removePrefix("0x").lowercase().padStart(64, '0')
        val calldata = "0x" + selector.joinToString("") { "%02x".format(it) } + ownerPad
        val tx       = Transaction.createEthCallTransaction(null, tokenAddress, calldata)
        val resp     = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (resp.hasError()) return BigInteger.ZERO
        val raw = resp.value?.removePrefix("0x")?.takeIf { it.isNotEmpty() } ?: return BigInteger.ZERO
        return BigInteger(raw, 16)
    }

    private fun getTokenAllowance(tokenAddress: String, spenderAddress: String): BigInteger {
        val selector   = Hash.sha3("allowance(address,address)".toByteArray()).copyOf(4)
        val ownerPad   = credentials.address.removePrefix("0x").lowercase().padStart(64, '0')
        val spenderPad = spenderAddress.removePrefix("0x").lowercase().padStart(64, '0')
        val calldata   = "0x" + selector.joinToString("") { "%02x".format(it) } + ownerPad + spenderPad
        val tx         = Transaction.createEthCallTransaction(null, tokenAddress, calldata)
        val resp       = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (resp.hasError()) return BigInteger.ZERO
        val raw = resp.value?.removePrefix("0x")?.takeIf { it.isNotEmpty() } ?: return BigInteger.ZERO
        return BigInteger(raw, 16)
    }
}
