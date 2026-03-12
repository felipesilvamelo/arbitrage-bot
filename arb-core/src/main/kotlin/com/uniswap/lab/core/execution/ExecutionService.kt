package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexInventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.core.service.TelegramNotifier
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.RawTransactionManager
import org.web3j.tx.gas.StaticGasProvider
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * "Braço" executor do bot — responsabilidade única: execução on-chain de trades.
 *
 * Responsável por:
 *  - Infraestrutura Web3j (simulação eth_call, envio de tx, polling de recibo)
 *  - Leitura de preço DEX via StateView.getSlot0()
 *  - Verificação de saldo pré-trade ([checkTradeBalance])
 *  - Resiliência RPC ([withRetry])
 *
 * Delegações:
 *  - Construção de calldata ABI → [TransactionFactory]
 *  - Saldos, allowances e gestão de aprovações/resgate → [com.uniswap.lab.core.blockchain.WalletManager]
 *
 * Travas de segurança preservadas e imutáveis:
 *  - [MIN_GAS_RESERVE] = 0.01 ETH — reserva absoluta de gás
 */
@Service
class ExecutionService(
    private val web3j:         Web3j,
    private val credentials:   Credentials,
    private val priceFeed:     PriceFeed,
    private val metrics:       ArbitrageMetrics,
    private val telegram:      TelegramNotifier,
    private val defaults:      ArbitrageDefaults,
    private val objectMapper:  ObjectMapper,
    private val routerV2Address: String,
    private val txFactory:     TransactionFactory,
    private val wallet:        WalletManager,
    private val cexInventory:  CexInventoryService,
    private val loggingConfig: ArbitrageLoggingConfig,
    @Value("\${arbitrage.eth-usdc.pool-fee:500}")
    private val ethUsdcPoolFee: Int = 500,
    @Value("\${arbitrage.eth-usdc.pool-tick-spacing:10}")
    private val ethUsdcTickSpacing: Int = 10,
) {
    private val log = LoggerFactory.getLogger(ExecutionService::class.java)

    // Rate-limit por par+motivo para logs de skip de saldo em checkPairTradeBalance
    private val lastBalanceSkipLogTimes = ConcurrentHashMap<String, Long>()

    companion object {
        // ── Contracts ──────────────────────────────────────────────────────────
        private const val STATE_VIEW_ADDRESS = "0xa3c0c9b65bad0b08107aa264b0f3db444b867a71"

        // ── Tokens (Base mainnet) ───────────────────────────────────────────────
        private const val WETH_ADDRESS = "0x0000000000000000000000000000000000000000"
        private const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"

        // ── Pool hooks address (ETH/USDC, sem hooks) ──────────────────────────
        private const val POOL_HOOKS = "0x0000000000000000000000000000000000000000"

        // ── Network ────────────────────────────────────────────────────────────
        private const val BASE_CHAIN_ID = 8453L
        val GAS_PRICE = BigInteger.valueOf(100_000_000L)   // 0.1 gwei
        /** Teto de gas enviado na transação on-chain (campo `gas` do RLP). Não é custo esperado. */
        val TX_GAS_LIMIT_CAP = BigInteger.valueOf(2_000_000L)
        /** Consumo esperado de gas para estimativa de custo (profitability + preflight). */
        val GAS_ESTIMATE     = BigInteger.valueOf(200_000L)

        // ── Constants ──────────────────────────────────────────────────────────
        private val WEI_PER_ETH       = BigDecimal("1e18")
        private val USDC_DECIMALS     = BigDecimal("1000000")         // 10^6
        private val TWO_POW_96        = BigDecimal("79228162514264337593543950336")
        private val DECIMAL_ADJUSTMENT = BigDecimal("1000000000000") // 10^12 (18−6 decimais)

        // ── Gas Safety Net (absoluto, imutável) ────────────────────────────────
        // Piso de segurança gravado em código — independente da config YAML.
        // checkTradeBalance() bloqueia qualquer SELL que deixaria o saldo abaixo deste valor.
        val MIN_GAS_RESERVE       = BigDecimal("0.01")   // 0.01 ETH — trava absoluta
        private val MIN_ETH_BUFFER = BigDecimal("0.001") // margem adicional sobre o custo de gás

        private val USDC_COST_BUFFER = BigDecimal("1.01") // +1% de margem no custo USDC esperado

        /**
         * Fee tiers padrão do Uniswap V4 e seus tick spacings correspondentes.
         * Usados pela descoberta automática de pool no startup.
         */
        val KNOWN_FEE_TIERS = listOf(100 to 1, 500 to 10, 3000 to 60, 10000 to 200)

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
        val c0 = if (WETH_ADDRESS.lowercase() < USDC_ADDRESS.lowercase()) WETH_ADDRESS else USDC_ADDRESS
        val c1 = if (WETH_ADDRESS.lowercase() < USDC_ADDRESS.lowercase()) USDC_ADDRESS else WETH_ADDRESS
        val poolId   = txFactory.computePoolId(c0, c1, ethUsdcPoolFee, ethUsdcTickSpacing, POOL_HOOKS)
        val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

        if (response.hasError())
            throw RuntimeException("StateView.getSlot0 falhou: ${response.error.message}")

        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) {
            log.warn("[DEX] Pool não encontrada ou não inicializada (fee={}, tickSpacing={}).",
                ethUsdcPoolFee, ethUsdcTickSpacing)
            return null
        }
        val resultBytes  = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val sqrtPriceX96 = BigInteger(1, resultBytes.copyOfRange(0, 32))
        if (sqrtPriceX96 == BigInteger.ZERO) {
            log.warn("[DEX] Pool não inicializada — sqrtPriceX96=0 (fee={}, tickSpacing={}).",
                ethUsdcPoolFee, ethUsdcTickSpacing)
            return null
        }
        val sqrtRatio = BigDecimal(sqrtPriceX96).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
        val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
        return priceRaw.multiply(DECIMAL_ADJUSTMENT).setScale(2, RoundingMode.HALF_UP)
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

    /** @see com.uniswap.lab.core.blockchain.WalletManager.ensureApprovals */
    fun ensureApprovals() = wallet.ensureApprovals()

    // ─── Emergency token recovery (delegado ao WalletManager) ────────────────

    /** @see com.uniswap.lab.core.blockchain.WalletManager.requestEmergencyWithdraw */
    fun requestEmergencyWithdraw(tokenAddress: String) = wallet.requestEmergencyWithdraw(tokenAddress)

    /** @see com.uniswap.lab.core.blockchain.WalletManager.emergencyWithdraw */
    fun emergencyWithdraw() = wallet.emergencyWithdraw()


    /**
     * Resultado da descoberta automática de pool via [discoverActivePool].
     * Contém o fee tier real encontrado on-chain e o preço atual da pool.
     */
    data class PoolDiscovery(
        val feeTier: Int,
        val tickSpacing: Int,
        val price: BigDecimal,
    )

    /**
     * Resultado de [executePairTrade] — encapsula sucesso/falha sem acoplamento a ETH.
     */
    data class PairTradeResult(
        val success: Boolean,
        val txHash: String? = null,
        val revertReason: String? = null,
        val gasUsed: Long? = null,
    )

    /**
     * Lê sqrtPriceX96 da pool do par informado via StateView.getSlot0(bytes32 poolId).
     * Versão pair-aware de [fetchDexPrice] — suporta qualquer par configurado.
     *
     * @throws RuntimeException em caso de falha RPC (para que [withRetry] possa fazer retry)
     * @return preço humano (USDC/base) ou null se a pool não estiver inicializada
     */
    fun fetchDexPrice(pair: PairConfig): BigDecimal? {
        val (c0, c1) = sortedTokens(pair)
        val poolId   = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
        val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

        if (response.hasError())
            throw RuntimeException("StateView.getSlot0 falhou [${pair.id}]: ${response.error.message}")

        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) {
            log.warn("[DEX][{}] Pool não encontrada (fee={}, tickSpacing={}).",
                pair.id, pair.poolFee, pair.poolTickSpacing)
            return null
        }
        val resultBytes  = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val sqrtPriceX96 = BigInteger(1, resultBytes.copyOfRange(0, 32))
        if (sqrtPriceX96 == BigInteger.ZERO) {
            log.warn("[DEX][{}] Pool não inicializada — sqrtPriceX96=0.", pair.id)
            return null
        }

        val sqrtRatio = BigDecimal(sqrtPriceX96).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
        val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)

        // Conversão para preço humano (USDC por unidade de base token):
        // Se base = token0: price = priceRaw × 10^(d_base - d_quote)
        // Se base = token1: price = 10^(d_base - d_quote) / priceRaw
        return if (pair.baseIsToken0) {
            priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
        } else {
            pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)
        }
    }

    /**
     * Lê a liquidez in-range atual da pool V4 via StateView.getLiquidity(bytes32 poolId).
     *
     * Retorna uint128 (liquidez do tick ativo) ou null em caso de erro RPC.
     * Usado pelo [com.uniswap.lab.engine.eth.ArbEngine] para calcular impacto de preço
     * em tempo real — eliminando a estimativa estática [PairConfig.priceImpactEstPct].
     */
    fun fetchPoolLiquidity(pair: PairConfig): BigInteger? {
        val (c0, c1) = sortedTokens(pair)
        val poolId   = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
        val selector = Hash.sha3("getLiquidity(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (response.hasError() || response.value.isNullOrEmpty()) return null
        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) return null
        // getLiquidity retorna uint128, ABI-padded para 32 bytes big-endian
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return BigInteger(1, bytes.copyOfRange(0, 32))
    }

    /**
     * Descobre o fee tier ativo da pool V4 para [pair] tentando todos os tiers conhecidos.
     *
     * Percorre [KNOWN_FEE_TIERS] em ordem crescente (mais barato primeiro) e retorna
     * o primeiro tier onde [StateView.getSlot0] retorna sqrtPriceX96 > 0.
     *
     * Uso principal: validação de startup em [com.uniswap.lab.app.config.PairEngineConfig]
     * para detectar divergência entre o fee configurado no YAML e o pool real on-chain.
     *
     * @return [PoolDiscovery] com fee tier ativo e preço atual, ou null se nenhuma pool existir
     */
    fun discoverActivePool(pair: PairConfig): PoolDiscovery? {
        val (c0, c1) = sortedTokens(pair)
        for ((fee, tickSpacing) in KNOWN_FEE_TIERS) {
            val sqrt = probePoolSqrtPrice(c0, c1, fee, tickSpacing, pair.hooksAddress)
                ?: continue
            if (sqrt == BigInteger.ZERO) continue

            val sqrtRatio = BigDecimal(sqrt).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
            val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
            val price = if (pair.baseIsToken0)
                priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)

            return PoolDiscovery(fee, tickSpacing, price)
        }
        return null
    }

    /**
     * Tenta ler sqrtPriceX96 de uma pool V4 específica via [StateView.getSlot0].
     * Retorna null (sem lançar exceção) se a pool não existir ou se ocorrer erro de RPC.
     */
    private fun probePoolSqrtPrice(
        c0: String, c1: String, fee: Int, tickSpacing: Int, hooks: String,
    ): BigInteger? {
        return try {
            val poolId   = txFactory.computePoolId(c0, c1, fee, tickSpacing, hooks)
            val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
            val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
            val response = web3j.ethCall(
                Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata),
                DefaultBlockParameterName.LATEST,
            ).send()
            if (response.hasError() || response.value.isNullOrEmpty()) return null
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) return null
            BigInteger(1, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyOfRange(0, 32))
        } catch (_: Exception) { null }
    }

    /**
     * Executa um swap na Uniswap V4 para o par informado.
     *
     * Versão pair-aware de [executeTrade] — suporta qualquer par ERC-20/USDC
     * além de ETH/USDC. Responsabilidade reduzida: não gerencia saldos nem dashboard
     * (delegado ao [com.uniswap.lab.engine.eth.ArbEngine] que chama este método).
     *
     * @param pair       Configuração do par (tokens, pool, decimais)
     * @param direction  Direção DEX do trade
     * @param amount     Volume em unidades humanas do base token (ex: 1.5 LINK)
     * @param dexPrice   Preço DEX atual (USDC por unidade de base)
     * @param expectedMetrics Métricas pré-calculadas para logging (opcional)
     * @return [PairTradeResult] com sucesso/falha, txHash e motivo de revert se houver
     */
    fun executePairTrade(
        pair:            PairConfig,
        direction:       TradeDirection,
        amount:          BigDecimal,
        dexPrice:        BigDecimal,
        expectedMetrics: TradeMetrics? = null,
        slippageOverrideBps: Int? = null,
    ): PairTradeResult {
        val side             = direction.label
        val slippageBps = slippageOverrideBps ?: defaults.slippageBps

        // ── Ordenação e parâmetros de swap ────────────────────────────────────
        val (currency0, currency1) = sortedTokens(pair)
        val zeroForOne             = pair.computeZeroForOne(direction)

        val baseUnits  = BigDecimal.TEN.pow(pair.baseToken.decimals)
        val quoteUnits = BigDecimal.TEN.pow(pair.quoteToken.decimals)

        val amountBaseUnits = amount.multiply(baseUnits).toBigInteger()

        // amountSpecified sempre negativo → exactIn do token de entrada
        val amountSpec: BigInteger = when (direction) {
            TradeDirection.DEX_SELL -> amountBaseUnits.negate()
            TradeDirection.DEX_BUY  -> amount.multiply(dexPrice).multiply(quoteUnits)
                .toBigInteger().negate()
        }

        // ETH nativo como msg.value apenas quando vendendo ETH (base nativo) no DEX
        val txValue: BigInteger = if (pair.baseIsNativeEth && direction == TradeDirection.DEX_SELL)
            amountBaseUnits else BigInteger.ZERO

        // ── Pin de bloco (sqrtPrice + simulação no mesmo bloco) ───────────────
        val simBlock = DefaultBlockParameter.valueOf(
            web3j.ethBlockNumber().send().blockNumber
        )
        val execSqrtPrice = fetchExecPoolSqrtPrice(pair, simBlock) ?: run {
            log.warn("[EXEC][{}] Pool de execução vazia ou não inicializada.", pair.id)
            return PairTradeResult(success = false, revertReason = "Pool não inicializada")
        }

        // ── Calldata ─────────────────────────────────────────────────────────
        val encoded  = txFactory.encodeSwapArgs(
            currency0, currency1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress,
            zeroForOne, amountSpec, execSqrtPrice, slippageBps
        )
        val calldata  = encoded.calldata
        val sqrtLimit = encoded.sqrtLimit

        val txManager   = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val gasProvider = StaticGasProvider(GAS_PRICE, TX_GAS_LIMIT_CAP)

        // ── Simulação eth_call ────────────────────────────────────────────────
        log.info("[SIMULATION][{}] amountSpec={} wei  side={}", pair.id, amountSpec.abs(), side)
        val simTx     = Transaction.createFunctionCallTransaction(
            credentials.address, null,
            gasProvider.gasPrice, gasProvider.gasLimit,
            routerV2Address, txValue, calldata
        )
        val simResult = web3j.ethCall(simTx, simBlock).send()
        if (simResult.hasError() || txFactory.isRevertData(simResult.value)) {
            val rawValue = simResult.value?.takeIf { it.isNotEmpty() && it != "0x" }
            val reason   = when {
                rawValue != null     -> txFactory.decodeRevertReason(rawValue)
                simResult.hasError() -> simResult.error?.message ?: "(sem mensagem)"
                else                 -> txFactory.decodeRevertReason(simResult.value)
            }
            log.warn(objectMapper.writeValueAsString(TradeEvent(
                event   = "TRADE_REVERT",
                stage   = "SIMULATION",
                pair    = pair.id,
                side    = side,
                sizeBase = amount.toPlainString(),
                context = TradeContext(
                    wallet            = credentials.address,
                    ethBalanceBefore  = "N/A",
                    usdcBalanceBefore = "N/A",
                    usdcAllowance     = wallet.getTokenAllowance(
                        pair.quoteToken.address, routerV2Address).toString(),
                    dexPrice          = dexPrice.toPlainString(),
                    sqrtPriceX96      = execSqrtPrice.toString(),
                    sqrtLimit         = sqrtLimit.toString(),
                    poolFee           = pair.poolFee,
                    poolTickSpacing   = pair.poolTickSpacing
                ),
                error = TradeError(reason = reason, rawData = rawValue)
            )))
            return PairTradeResult(success = false, revertReason = reason)
        }

        // ── Envio da transação ────────────────────────────────────────────────
        val response = txManager.sendTransaction(
            gasProvider.gasPrice, gasProvider.gasLimit,
            routerV2Address, calldata, txValue
        )
        val txHash = response.transactionHash ?: run {
            val msg = response.error?.message ?: "No txHash"
            log.error(objectMapper.writeValueAsString(TradeEvent(
                event = "TRADE_REVERT", stage = "DISPATCH",
                pair = pair.id, side = side, sizeBase = amount.toPlainString(),
                error = TradeError(reason = msg)
            )))
            return PairTradeResult(success = false, revertReason = msg)
        }

        log.info(objectMapper.writeValueAsString(TradeEvent(
            event = "TRADE_DISPATCHED", stage = "EXECUTION",
            pair = pair.id, side = side, sizeBase = amount.toPlainString(),
            metrics = expectedMetrics?.copy(txHash = txHash)
        )))

        // ── Polling de recibo ─────────────────────────────────────────────────
        val receipt = pollReceipt(txHash) ?: run {
            log.warn("[{}] TRADE SEM RECIBO APÓS 30s txHash={}", pair.id, txHash)
            return PairTradeResult(success = false, txHash = txHash,
                revertReason = "Timeout aguardando recibo")
        }

        if (receipt.status == "0x0") {
            val reason = fetchRevertReason(txHash)
            log.error(objectMapper.writeValueAsString(TradeEvent(
                event = "TRADE_REVERT", stage = "EXECUTION",
                pair = pair.id, side = side, sizeBase = amount.toPlainString(),
                metrics = expectedMetrics?.copy(txHash = txHash),
                error = TradeError(reason = reason, gasUsed = receipt.gasUsed.toLong())
            )))
            return PairTradeResult(success = false, txHash = txHash,
                revertReason = reason, gasUsed = receipt.gasUsed.toLong())
        }

        log.info(objectMapper.writeValueAsString(TradeEvent(
            event = "TRADE_SUCCESS", stage = "EXECUTION",
            pair = pair.id, side = side, sizeBase = amount.toPlainString(),
            metrics = expectedMetrics?.copy(txHash = txHash)
        )))

        return PairTradeResult(success = true, txHash = txHash)
    }

    /**
     * Loga um motivo de skip de saldo com rate-limit por par+motivo.
     * Silencioso se [ArbitrageLoggingConfig.skipLogsEnabled] = false.
     */
    private fun logBalanceSkipIfDue(pairId: String, reason: String, msg: String, vararg args: Any) {
        if (!loggingConfig.skipLogsEnabled) return
        val key = "$pairId:$reason"
        val now = System.currentTimeMillis()
        val last = lastBalanceSkipLogTimes[key] ?: 0L
        if (now - last < loggingConfig.skipLogIntervalMs) return
        lastBalanceSkipLogTimes[key] = now
        log.warn(msg, *args)
    }

    /**
     * Verifica saldo e aprovação pré-trade para um par genérico.
     *
     * Para DEX_SELL de base ERC-20 (LINK, cbETH): verifica saldo do base token.
     * Para DEX_SELL de ETH nativo: mesma lógica do [checkTradeBalance] original.
     * Para DEX_BUY (qualquer par): verifica saldo USDC e allowance.
     * Sempre verifica reserva de ETH para gás (gás é sempre ETH na Base).
     *
     * @param pair              Configuração do par
     * @param direction         Direção do trade
     * @param amount            Volume em unidades humanas do base token
     * @param dexPrice          Preço DEX atual (USDC por base)
     * @param ethBalance        Saldo ETH da carteira (para verificação de gás)
     * @param preloadedBase     Saldo pré-lido do base token (evita RPC extra)
     * @param preloadedQuote    Saldo pré-lido do quote token / USDC (evita RPC extra)
     */
    fun checkPairTradeBalance(
        pair:           PairConfig,
        direction:      TradeDirection,
        amount:         BigDecimal,
        dexPrice:       BigDecimal,
        ethBalance:     BigDecimal,
        preloadedBase:  BigDecimal? = null,
        preloadedQuote: BigDecimal? = null,
    ): Boolean {
        return try {
            val gasCostEth = BigDecimal(TX_GAS_LIMIT_CAP.multiply(GAS_PRICE))
                .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            val ethReserve = gasCostEth.add(MIN_ETH_BUFFER)

            when (direction) {
                TradeDirection.DEX_SELL -> {
                    if (pair.baseIsNativeEth) {
                        // ETH nativo: lógica idêntica ao checkTradeBalance original
                        val totalRequired = amount.add(ethReserve)
                        if (ethBalance < totalRequired) {
                            logBalanceSkipIfDue(pair.id, "ETH_INSUF_SELL",
                                "SKIP[{}] ETH insuficiente SELL: {} < {}",
                                pair.id, ethBalance.setScale(6, RoundingMode.HALF_UP), totalRequired.setScale(6))
                            return false
                        }
                        val postTradeEth = ethBalance.subtract(amount).subtract(gasCostEth)
                        if (postTradeEth < MIN_GAS_RESERVE) {
                            logBalanceSkipIfDue(pair.id, "GAS_RESERVE_SELL",
                                "SKIP[{}] Reserva gás insuficiente pós-SELL: {} ETH",
                                pair.id, postTradeEth.setScale(6, RoundingMode.HALF_UP))
                            return false
                        }
                    } else {
                        // Base ERC-20 (LINK, cbETH): verifica base token + ETH para gás
                        val baseBalance = preloadedBase ?: run {
                            val raw = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
                            BigDecimal(raw).divide(BigDecimal.TEN.pow(pair.baseToken.decimals),
                                pair.baseToken.decimals, RoundingMode.HALF_UP)
                        }
                        if (baseBalance < amount) {
                            logBalanceSkipIfDue(pair.id, "BASE_INSUF_SELL",
                                "SKIP[{}] {} insuficiente SELL: {} < {}",
                                pair.id, pair.baseToken.symbol,
                                baseBalance.setScale(6, RoundingMode.HALF_UP),
                                amount.setScale(6, RoundingMode.HALF_UP))
                            return false
                        }
                        // Mesmo para ERC-20, ETH é necessário para gás
                        if (ethBalance < ethReserve) {
                            logBalanceSkipIfDue(pair.id, "ETH_GAS_ERC20_SELL",
                                "SKIP[{}] ETH insuficiente para gás: {} < {}",
                                pair.id, ethBalance.setScale(6), ethReserve.setScale(6))
                            return false
                        }
                    }
                }
                TradeDirection.DEX_BUY -> {
                    // Quote (USDC): verifica saldo e allowance
                    val requiredQuote = amount.multiply(dexPrice).multiply(USDC_COST_BUFFER)
                        .setScale(2, RoundingMode.UP)
                    val requiredQuoteRaw = requiredQuote
                        .multiply(BigDecimal.TEN.pow(pair.quoteToken.decimals))
                        .toBigInteger()

                    val quoteBalance = preloadedQuote ?: run {
                        val raw = wallet.getErc20BalanceRaw(pair.quoteToken.address, wallet.walletAddress)
                        BigDecimal(raw).divide(BigDecimal.TEN.pow(pair.quoteToken.decimals),
                            pair.quoteToken.decimals, RoundingMode.HALF_UP)
                    }
                    if (quoteBalance < requiredQuote) {
                        logBalanceSkipIfDue(pair.id, "QUOTE_INSUF_BUY",
                            "SKIP[{}] {} insuficiente BUY: precisa {} tem {}",
                            pair.id, pair.quoteToken.symbol, requiredQuote.toPlainString(),
                            quoteBalance.setScale(2, RoundingMode.HALF_UP))
                        return false
                    }
                    val allowance = wallet.getTokenAllowance(pair.quoteToken.address, routerV2Address)
                    if (allowance < requiredQuoteRaw) {
                        logBalanceSkipIfDue(pair.id, "ALLOWANCE_BUY",
                            "SKIP[{}] {} sem aprovação Router: allowance={} necessário={}",
                            pair.id, pair.quoteToken.symbol, allowance, requiredQuoteRaw)
                        return false
                    }
                    if (ethBalance < ethReserve) {
                        logBalanceSkipIfDue(pair.id, "ETH_GAS_BUY",
                            "SKIP[{}] ETH insuficiente para gás: {} < {}",
                            pair.id, ethBalance.setScale(6), ethReserve.setScale(6))
                        return false
                    }
                }
            }
            true
        } catch (ex: Exception) {
            log.error("[{}] Erro ao verificar saldo pré-trade: {}", pair.id, ex.message)
            false
        }
    }

    // ─── Token ordering ───────────────────────────────────────────────────────

    /** Ordena tokens do par genérico para compatibilidade com Uniswap V4 (endereço crescente). */
    private fun sortedTokens(pair: PairConfig): Pair<String, String> =
        if (pair.baseToken.address.lowercase() < pair.quoteToken.address.lowercase())
            pair.baseToken.address to pair.quoteToken.address
        else
            pair.quoteToken.address to pair.baseToken.address

    /** Versão pair-aware de [fetchExecPoolSqrtPrice] — usado por [executePairTrade]. */
    private fun fetchExecPoolSqrtPrice(
        pair:  PairConfig,
        block: DefaultBlockParameter = DefaultBlockParameterName.LATEST,
    ): BigInteger? {
        return try {
            val (c0, c1) = sortedTokens(pair)
            val poolId   = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
            val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
            val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
            val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
            val response = web3j.ethCall(tx, block).send()

            if (response.hasError()) {
                log.warn("[EXEC POOL][{}] getSlot0 falhou: {}", pair.id, response.error.message)
                return null
            }
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) {
                log.warn("[EXEC POOL][{}] Pool não encontrada — fee={} tickSpacing={}",
                    pair.id, pair.poolFee, pair.poolTickSpacing)
                return null
            }
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val sqrt  = BigInteger(1, bytes.copyOfRange(0, 32))
            if (sqrt == BigInteger.ZERO) {
                log.warn("[EXEC POOL][{}] Pool não inicializada — sqrtPriceX96=0", pair.id)
                return null
            }
            sqrt
        } catch (ex: Exception) {
            log.error("[EXEC POOL][{}] Erro ao consultar pool: {}", pair.id, ex.message)
            null
        }
    }


    // ─── Revert helpers ───────────────────────────────────────────────────────

    private fun fetchRevertReason(txHash: String): String {
        return try {
            val tx = web3j.ethGetTransactionByHash(txHash).send().transaction.orElse(null)
                ?: return "(transação não encontrada)"
            val callTx = Transaction.createEthCallTransaction(tx.from, tx.to, tx.input)
            val resp   = web3j.ethCall(callTx, DefaultBlockParameterName.LATEST).send()
            when {
                resp.hasError()          -> resp.error?.message ?: "(erro RPC sem mensagem)"
                txFactory.isRevertData(resp.value) -> txFactory.decodeRevertReason(resp.value)
                else                     -> "(sem dados de revert — talvez revert() sem mensagem)"
            }
        } catch (ex: Exception) {
            "(erro ao buscar motivo: ${ex.message})"
        }
    }

}
