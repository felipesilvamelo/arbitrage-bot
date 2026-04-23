package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.models.TradeEvent
import com.uniswap.lab.domain.models.TradeMetrics
import com.uniswap.lab.domain.models.TradeContext
import com.uniswap.lab.domain.models.TradeError
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.blockchain.NonceManager
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.core.config.ArbitrageLoggingConfig
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.utils.Numeric
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Executor de trades on-chain para a Uniswap V4.
 *
 * Responsável por:
 *  - Execução de swaps (simulação eth_call, envio de tx, polling de recibo)
 *  - Verificação de saldo pré-trade ([checkPairTradeBalance])
 *  - Resiliência RPC ([withRetry])
 *
 * Delegações:
 *  - Construção de calldata ABI → [TransactionFactory]
 *  - Leitura de estado on-chain (preço, liquidez, discovery) → [PoolStateReader]
 *  - Saldos e allowances → [com.uniswap.lab.core.blockchain.WalletManager]
 *
 * Travas de segurança preservadas e imutáveis:
 *  - [MIN_GAS_RESERVE] = 0.01 ETH — reserva absoluta de gás
 */
@Service
class ExecutionService(
    private val web3j:           Web3j,
    @org.springframework.beans.factory.annotation.Qualifier("dispatchWeb3j")
    private val dispatchWeb3j:   Web3j,
    private val credentials:     Credentials,
    private val defaults:        ArbitrageDefaults,
    private val objectMapper:    ObjectMapper,
    private val routerV2Address: String,
    private val txFactory:       TransactionFactory,
    private val wallet:          WalletManager,
    private val loggingConfig:   ArbitrageLoggingConfig,
    private val gasPriceOracle:  GasPriceOracle,
    private val nonceManager:    NonceManager,
    @org.springframework.beans.factory.annotation.Value("\${blockchain.receipt-poll-max-attempts:15}")
    private val receiptMaxAttempts: Int,
) {
    private val log = LoggerFactory.getLogger(ExecutionService::class.java)

    // Rate-limit por par+motivo para logs de skip de saldo em checkPairTradeBalance
    private val lastBalanceSkipLogTimes = ConcurrentHashMap<String, Long>()

    companion object {
        // ── Network ────────────────────────────────────────────────────────────
        private const val BASE_CHAIN_ID = 8453L
        /** Mantido apenas para retrocompatibilidade com callers de estimativa de custo.
         *  O gas real das txs é agora dinâmico via [GasPriceOracle]. */
        val GAS_PRICE = BigInteger.valueOf(100_000_000L)   // 0.1 gwei (estimativa)
        /** Teto de gas enviado na transação on-chain (campo `gas` do RLP). Não é custo esperado. */
        val TX_GAS_LIMIT_CAP = BigInteger.valueOf(2_000_000L)
        /** Consumo esperado de gas para estimativa de custo (profitability + preflight). */
        val GAS_ESTIMATE     = BigInteger.valueOf(200_000L)

        // ── Constants ──────────────────────────────────────────────────────────
        private val WEI_PER_ETH       = BigDecimal("1e18")
        private val USDC_DECIMALS     = BigDecimal("1000000")         // 10^6

        // ── Gas Safety Net (absoluto, imutável) ────────────────────────────────
        // Piso de segurança gravado em código — independente da config YAML.
        // checkPairTradeBalance() bloqueia qualquer SELL que deixaria o saldo abaixo deste valor.
        val MIN_GAS_RESERVE       = BigDecimal("0.01")   // 0.01 ETH nativo (gas) — trava absoluta; independente do token base do par
        private val MIN_ETH_BUFFER = BigDecimal("0.001") // margem adicional sobre o custo de gás

        // USDC_COST_BUFFER: margem de segurança para verificação de saldo DEX pré-trade.
        // NÃO confundir com CEX_BUY_BUFFER (removido): este não entra na ordem CEX,
        // apenas garante que a carteira tem USDC suficiente incluindo variação de preço.
        private val USDC_COST_BUFFER = BigDecimal("1.01") // +1% de margem no custo USDC esperado

        private const val MAX_UINT256 =
            "115792089237316195423570985008687907853269984665640564039457584007913129639935"

        // ── Receipt polling ────────────────────────────────────────────────────
        private const val RECEIPT_POLL_INITIAL_MS = 500L   // primeiro delay; dobra até cap
        private const val RECEIPT_POLL_MAX_MS     = 5_000L // cap de backoff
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

    /**
     * Aguarda recibo de [txHash] com backoff exponencial (500 ms → 1 s → 2 s → … → 5 s).
     * Falha mais rápido em transações genuinamente perdidas sem sacrificar confiabilidade
     * nas tentativas iniciais.
     */
    private fun pollReceipt(txHash: String): TransactionReceipt? {
        var delay = RECEIPT_POLL_INITIAL_MS
        for (attempt in 1..receiptMaxAttempts) {
            val opt = dispatchWeb3j.ethGetTransactionReceipt(txHash).send().transactionReceipt
            if (opt.isPresent) return opt.get()
            log.debug(
                "TRADE AGUARDANDO RECIBO  txHash={}  tentativa={}/{}  próximo={}ms",
                txHash, attempt, receiptMaxAttempts, delay
            )
            if (attempt < receiptMaxAttempts) {
                Thread.sleep(delay)
                delay = minOf(delay * 2, RECEIPT_POLL_MAX_MS)
            }
        }
        return null
    }

    /**
     * Resultado de [executePairTrade] — encapsula sucesso/falha sem acoplamento a ETH.
     *
     * [actualOutputAmount]: output real do swap em unidades humanas do token base.
     * Para DEX_BUY (exactIn de USDC): capturado via delta de saldo pós-confirmação — pode
     * diferir de [amount] devido à taxa da pool e slippage de execução.
     * Para DEX_SELL (exactIn de base token): igual a [amount] por definição do exactIn.
     * null = não foi possível capturar (erro de RPC pós-confirmação).
     */
    data class PairTradeResult(
        val success: Boolean,
        val txHash: String? = null,
        val revertReason: String? = null,
        val gasUsed: Long? = null,
        val actualOutputAmount: BigDecimal? = null,
    )

    /**
     * Executa um swap na Uniswap V4 para o par informado.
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
        /** sqrtPriceX96 pré-carregado do WebSocket (evita eth_call de getSlot0).
         *  Quando fornecido e não-nulo, [fetchExecPoolSqrtPrice] é ignorado. */
        preloadedSqrtPrice: BigInteger? = null,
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

        // Para DEX_BUY (exactIn de USDC → output variável de base token), captura saldo
        // pré-swap para calcular actualOutputAmount = balanceAfter - balanceBefore
        val baseBalanceBefore: BigInteger? = if (direction == TradeDirection.DEX_BUY) {
            runCatching {
                if (pair.baseIsNativeEth) wallet.getEthBalanceRaw(wallet.walletAddress)
                else wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
            }.getOrNull()
        } else null

        // ── Pin de bloco para simulação ───────────────────────────────────────
        val simBlock = DefaultBlockParameter.valueOf(
            web3j.ethBlockNumber().send().blockNumber
        )

        // Usa sqrtPriceX96 pré-carregado do WebSocket (zero eth_call) quando disponível;
        // cai para eth_call de getSlot0 apenas se não fornecido ou se a pool não estiver ativa.
        val execSqrtPrice = preloadedSqrtPrice?.takeIf { it > BigInteger.ZERO }
            ?: fetchExecPoolSqrtPrice(pair, simBlock)
            ?: run {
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

        // ── Gas EIP-1559 dinâmico ─────────────────────────────────────────────
        // Busca baseFee + priorityFee do bloco atual antes de simular e enviar.
        val gasParams = gasPriceOracle.fetchEip1559Params()

        // ── Simulação eth_call ────────────────────────────────────────────────
        log.info("[SIMULATION][{}] amountSpec={} wei  side={} maxFee={}gwei",
            pair.id, amountSpec.abs(), side,
            gasParams.maxFeePerGas.toBigDecimal().divide(java.math.BigDecimal("1000000000")).setScale(4, RoundingMode.HALF_UP))
        val simTx     = Transaction.createFunctionCallTransaction(
            credentials.address, null,
            gasParams.maxFeePerGas, TX_GAS_LIMIT_CAP,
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

        // ── Envio da transação EIP-1559 com nonce gerenciado ──────────────────
        // Ocultado através de RPC Privado (Flashbots/Bloxroute via dispatchWeb3j)
        // Obs: Em Web3j 4.10, AccessList (EIP-2930) não tem suporte fluente no builder 
        // do Transaction1559 (TransactionEncoder EIP-1559 RLP ignora List<AccessListObject>).
        // Por isso, despachamos o EIP-1559 padrão. O Anti-MEV vem primariamente
        // do uso de 'dispatchWeb3j' com isolamento do Mempool.
        val txNonce = nonceManager.getAndIncrement()
        val rawTx   = RawTransaction.createTransaction(
            BASE_CHAIN_ID,
            txNonce,
            TX_GAS_LIMIT_CAP,
            routerV2Address,
            txValue,
            calldata,
            gasParams.maxPriorityFeePerGas,
            gasParams.maxFeePerGas,
        )
        val signedTx = TransactionEncoder.signMessage(rawTx, BASE_CHAIN_ID, credentials)
        val response = dispatchWeb3j.ethSendRawTransaction(Numeric.toHexString(signedTx)).send()

        if (response.hasError()) {
            val msg = response.error?.message ?: "RPC error on send"
            // Se nonce inválido, sincroniza com a chain para próxima tentativa
            if (msg.contains("nonce", ignoreCase = true)) {
                log.warn("[EXEC][{}] Nonce inválido detectado — sincronizando com chain", pair.id)
                nonceManager.syncWithChain()
            }
            log.error(objectMapper.writeValueAsString(TradeEvent(
                event = "TRADE_REVERT", stage = "DISPATCH",
                pair = pair.id, side = side, sizeBase = amount.toPlainString(),
                error = TradeError(reason = msg)
            )))
            return PairTradeResult(success = false, revertReason = msg)
        }
        val txHash = response.transactionHash ?: run {
            val msg = "No txHash returned from node"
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
            // A tx foi despachada mas não confirmou em tempo hábil — pode ter sido minerada
            // em paralelo. Invalida o cache de ETH para que o próximo tick releia saldo real.
            wallet.invalidateEthBalanceCache(wallet.walletAddress)
            return PairTradeResult(success = false, txHash = txHash,
                revertReason = "Timeout aguardando recibo")
        }

        // Recibo obtido (sucesso ou revert) — gás foi consumido em ambos os casos.
        // Invalida o cache de ETH para que o saldo reflita o débito de gás no próximo read.
        // Este é o ponto canônico de invalidação: sem ele, o TTL estendido de 120s do
        // cache de saldo ETH ficaria servindo valor pré-gás por até 2 minutos no hot-path.
        wallet.invalidateEthBalanceCache(wallet.walletAddress)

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

        // Para DEX_BUY: calcula output real = diferença de saldo pós-confirmação
        // Para DEX_SELL (exactIn de base token): output confirmado = amount (semântica exactIn)
        val actualOutputAmount: BigDecimal? = when (direction) {
            TradeDirection.DEX_SELL -> amount
            TradeDirection.DEX_BUY  -> {
                if (baseBalanceBefore != null) {
                    runCatching {
                        val baseBalanceAfter = if (pair.baseIsNativeEth)
                            wallet.getEthBalanceRaw(wallet.walletAddress)
                        else
                            wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
                        var deltaRaw = baseBalanceAfter.subtract(baseBalanceBefore)
                        // Para ETH nativo: o gas da tx é deduzido do saldo ETH.
                        // Soma de volta para obter apenas o output do swap (não confundir gas com slippage).
                        // Usa effectiveGasPrice do recibo EIP-1559 (preço real pago), com fallback
                        // para GAS_PRICE estático caso o nó não retorne o campo (RPCs antigos).
                        if (pair.baseIsNativeEth) {
                            val effectivePrice = receipt.effectiveGasPrice
                                ?.let { Numeric.decodeQuantity(it) }
                                ?: GAS_PRICE
                            val gasWei = receipt.gasUsed?.multiply(effectivePrice) ?: BigInteger.ZERO
                            deltaRaw = deltaRaw.add(gasWei)
                        }
                        BigDecimal(deltaRaw).divide(baseUnits, pair.baseToken.decimals, RoundingMode.HALF_UP)
                            .max(BigDecimal.ZERO)
                    }.getOrElse { ex ->
                        log.warn("[EXEC][{}] Falha ao calcular actualOutputAmount pós-swap: {}", pair.id, ex.message)
                        null
                    }
                } else null
            }
        }

        if (actualOutputAmount != null && direction == TradeDirection.DEX_BUY) {
            log.info("[EXEC][{}] DEX_BUY output real={} {} (planejado={})",
                pair.id, actualOutputAmount.toPlainString(), pair.baseToken.symbol, amount.toPlainString())
        }

        return PairTradeResult(success = true, txHash = txHash, actualOutputAmount = actualOutputAmount)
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
                        // ERC-20: verificar saldo do token base + aprovação ao Router + ETH para gás.
                        // O swap on-chain na Uniswap exige o token na carteira — sem ele, a TX reverte.
                        val baseBalance = preloadedBase ?: run {
                            val raw = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
                            BigDecimal(raw).divide(
                                BigDecimal.TEN.pow(pair.baseToken.decimals),
                                pair.baseToken.decimals, RoundingMode.HALF_UP
                            )
                        }
                        if (baseBalance < amount) {
                            logBalanceSkipIfDue(pair.id, "BASE_INSUF_ERC20_SELL",
                                "SKIP[{}] {} insuficiente SELL: precisa {} tem {}",
                                pair.id, pair.baseToken.symbol,
                                amount.setScale(pair.baseToken.decimals, RoundingMode.HALF_UP),
                                baseBalance.setScale(pair.baseToken.decimals, RoundingMode.HALF_UP))
                            return false
                        }
                        val requiredBaseRaw = amount
                            .multiply(BigDecimal.TEN.pow(pair.baseToken.decimals))
                            .toBigInteger()
                        val allowance = wallet.getTokenAllowance(pair.baseToken.address, routerV2Address)
                        if (allowance < requiredBaseRaw) {
                            logBalanceSkipIfDue(pair.id, "ALLOWANCE_ERC20_SELL",
                                "SKIP[{}] {} sem aprovação Router SELL: allowance={} necessário={}",
                                pair.id, pair.baseToken.symbol, allowance, requiredBaseRaw)
                            return false
                        }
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
            val tx       = Transaction.createEthCallTransaction(null, "0xa3c0c9b65bad0b08107aa264b0f3db444b867a71", calldata)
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
