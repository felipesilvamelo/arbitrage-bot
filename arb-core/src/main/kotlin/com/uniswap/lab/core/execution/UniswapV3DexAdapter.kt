package com.uniswap.lab.core.execution

import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.blockchain.NonceManager
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageDefaults
import com.uniswap.lab.domain.dex.DexSwapPort
import com.uniswap.lab.domain.dex.DexSwapResult
import com.uniswap.lab.domain.dex.PoolDiscovery
import com.uniswap.lab.domain.dex.PoolPriceOffer
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.utils.Numeric
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Adapter DEX para o protocolo Uniswap V3 na rede Base.
 *
 * Implementa [DexSwapPort] usando o SwapRouter02 padrão do Uniswap V3 via
 * [exactInputSingle], eliminando a necessidade de um contrato customizado.
 *
 * Diferenças críticas em relação ao UniswapV4DexAdapter:
 *  - Router: SwapRouter02 (0x2626664c...) — chamada direta, sem contrato intermediário
 *  - Função: exactInputSingle((tokenIn,tokenOut,fee,recipient,amountIn,amountOutMin,sqrtLimit))
 *  - amountIn: POSITIVO (V4 usa amountSpecified NEGATIVO para exactIn)
 *  - tokenIn/tokenOut: explícitos (V4 usa currency0/1 + zeroForOne)
 *  - Price query: slot0() direto no pool contract (V4 usa StateView centralizado)
 *  - Pool discovery: factory.getPool(tokenA, tokenB, fee) → pool address
 *
 * Restrição: NÃO suporta ETH nativo (address 0x000...0) — use WETH9 ou mantenha o par em V4.
 * Todos os pares V3 devem ter base token ERC-20 (LINK, UNI, etc.).
 *
 * Travas de segurança preservadas (Delta-Neutra):
 *  - amountOutMinimum calculado via slippage × dexPrice — sem buffer multiplicador adicional
 *  - sqrtPriceLimitX96 = 0 (proteção via amountOutMinimum, não via price limit)
 *  - Simulação eth_call antes de qualquer dispatch on-chain
 */
class UniswapV3DexAdapter(
    private val web3j:          Web3j,
    @org.springframework.beans.factory.annotation.Qualifier("dispatchWeb3j")
    private val dispatchWeb3j:  Web3j,
    private val credentials:    Credentials,
    private val defaults:       ArbitrageDefaults,
    private val routerAddress:  String,
    private val factoryAddress: String,
    private val wallet:         WalletManager,
    private val gasPriceOracle: GasPriceOracle,
    private val nonceManager:   NonceManager,
    @org.springframework.beans.factory.annotation.Value("\${blockchain.receipt-poll-max-attempts:15}")
    private val receiptMaxAttempts: Int,
) : DexSwapPort {

    private val log = LoggerFactory.getLogger(UniswapV3DexAdapter::class.java)

    override val protocol: DexProtocol = DexProtocol.UNISWAP_V3

    /**
     * Cache determinístico de pool addresses. A tupla (tokenA, tokenB, fee) mapeia para um
     * endereço imutável — a factory V3 nunca substitui pools existentes. Popula-se lazy a
     * cada primeira resolução bem-sucedida, evitando N eth_call por par em cada tick do
     * hot-path (\`fetchPrice\` + \`fetchLiquidity\`).
     *
     * Chave normalizada: endereços em lowercase + ordem natural (menor token primeiro)
     * para garantir que (USDC,LINK,3000) e (LINK,USDC,3000) compartilhem a mesma entrada.
     */
    private val poolAddressCache = ConcurrentHashMap<Triple<String, String, Int>, String>()

    companion object {
        private const val BASE_CHAIN_ID    = 8453L
        /**
         * Gas limit máximo para dispatch da transação — protege contra gas runaway.
         * V3 exactInputSingle custa ~130-200k gas on-chain. Cap em 500k dá margem de 2-3×
         * sem superestimar o custo ETH no checkBalance em 13× (como ocorreria com 2M do V4).
         */
        private val TX_GAS_LIMIT_CAP       = BigInteger.valueOf(2_000_000L)
        /** Estimativa de gas usada APENAS no checkBalance — conservadora (2× custo real ~150k). */
        private val V3_GAS_ESTIMATE        = BigInteger.valueOf(300_000L)
        private val GAS_PRICE              = BigInteger.valueOf(100_000_000L) // 0.1 gwei (fallback)
        private val WEI_PER_ETH            = BigDecimal("1e18")
        private val USDC_COST_BUFFER       = BigDecimal("1.01")
        private val MIN_GAS_RESERVE        = BigDecimal("0.01")
        private val MIN_ETH_BUFFER         = BigDecimal("0.001")
        private const val RECEIPT_POLL_MS  = 2_000L

        /**
         * Fee tiers do Uniswap V3 e seus tick spacings correspondentes.
         * Idênticos ao V4 — usados para descoberta automática de pool.
         */
        val KNOWN_FEE_TIERS = listOf(100 to 1, 500 to 10, 3000 to 60, 10000 to 200)

        /** ABI selector de exactInputSingle((address,address,uint24,address,uint256,uint256,uint160)) */
        private val EXACT_INPUT_SINGLE_SELECTOR: ByteArray by lazy {
            Hash.sha3(
                "exactInputSingle((address,address,uint24,address,uint256,uint256,uint160))".toByteArray()
            ).copyOf(4)
        }

        /** ABI selector de getPool(address,address,uint24) — UniswapV3Factory */
        private val GET_POOL_SELECTOR: ByteArray by lazy {
            Hash.sha3("getPool(address,address,uint24)".toByteArray()).copyOf(4)
        }

        /** ABI selector de slot0() — UniswapV3Pool */
        private val SLOT0_SELECTOR: ByteArray by lazy {
            Hash.sha3("slot0()".toByteArray()).copyOf(4)
        }

        /** ABI selector de liquidity() — UniswapV3Pool */
        private val LIQUIDITY_SELECTOR: ByteArray by lazy {
            Hash.sha3("liquidity()".toByteArray()).copyOf(4)
        }
    }

    // ─── DexSwapPort: executeSwap ─────────────────────────────────────────────

    override fun executeSwap(
        pair:                PairConfig,
        direction:           TradeDirection,
        amount:              BigDecimal,
        dexPrice:            BigDecimal,
        slippageOverrideBps: Int?,
    ): DexSwapResult {
        if (pair.baseIsNativeEth) {
            return DexSwapResult(
                success      = false,
                revertReason = "UniswapV3DexAdapter não suporta ETH nativo (par ${pair.id}). " +
                               "Use DexProtocol.UNISWAP_V4 para pares com ETH nativo."
            )
        }

        val slippageBps = slippageOverrideBps ?: defaults.slippageBps
        val slippageFactor = BigDecimal.ONE.subtract(
            BigDecimal(slippageBps).divide(BigDecimal("10000"), 6, RoundingMode.HALF_UP)
        )

        val baseUnits  = BigDecimal.TEN.pow(pair.baseToken.decimals)
        val quoteUnits = BigDecimal.TEN.pow(pair.quoteToken.decimals)

        // tokenIn / tokenOut dependem da direção
        val (tokenIn, tokenOut, amountIn, amountOutMinimum) = when (direction) {
            TradeDirection.DEX_SELL -> {
                // Vender base token → receber USDC
                val ainRaw = amount.multiply(baseUnits).toBigInteger()
                val minOut = amount.multiply(dexPrice).multiply(quoteUnits)
                    .multiply(slippageFactor).setScale(0, RoundingMode.FLOOR).toBigInteger()
                SwapParams(pair.baseToken.address, pair.quoteToken.address, ainRaw, minOut)
            }
            TradeDirection.DEX_BUY -> {
                // Gastar USDC → receber base token
                val usdcAmount = amount.multiply(dexPrice)
                val ainRaw     = usdcAmount.multiply(quoteUnits).toBigInteger()
                val minOut     = amount.multiply(baseUnits)
                    .multiply(slippageFactor).setScale(0, RoundingMode.FLOOR).toBigInteger()
                SwapParams(pair.quoteToken.address, pair.baseToken.address, ainRaw, minOut)
            }
        }

        // Captura saldo do token de saída antes do swap (para calcular actualOutputAmount em DEX_BUY)
        val balanceBefore: BigInteger? = if (direction == TradeDirection.DEX_BUY) {
            runCatching {
                wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
            }.getOrNull()
        } else null

        // Codifica calldata exactInputSingle
        val calldata = encodeExactInputSingle(
            tokenIn          = tokenIn,
            tokenOut         = tokenOut,
            fee              = pair.poolFee,
            recipient        = credentials.address,
            amountIn         = amountIn,
            amountOutMinimum = amountOutMinimum,
        )

        val gasParams = gasPriceOracle.fetchEip1559Params()

        // Simulação eth_call pré-dispatch
        val simTx = Transaction.createFunctionCallTransaction(
            credentials.address, null,
            gasParams.maxFeePerGas, TX_GAS_LIMIT_CAP,
            routerAddress, BigInteger.ZERO, calldata
        )
        val simResult = web3j.ethCall(simTx, DefaultBlockParameterName.LATEST).send()
        if (simResult.hasError() || isRevertData(simResult.value)) {
            val reason = decodeRevertReason(simResult)
            log.warn("[V3][{}] Simulação reverteu: {}", pair.id, reason)
            return DexSwapResult(success = false, revertReason = reason)
        }

        // Despacha transação EIP-1559
        val txNonce = nonceManager.getAndIncrement()
        val rawTx = RawTransaction.createTransaction(
            BASE_CHAIN_ID,
            txNonce,
            TX_GAS_LIMIT_CAP,
            routerAddress,
            BigInteger.ZERO,
            calldata,
            gasParams.maxPriorityFeePerGas,
            gasParams.maxFeePerGas,
        )
        val signedTx = TransactionEncoder.signMessage(rawTx, BASE_CHAIN_ID, credentials)
        val response = dispatchWeb3j.ethSendRawTransaction(Numeric.toHexString(signedTx)).send()

        if (response.hasError()) {
            val msg = response.error?.message ?: "Erro RPC no dispatch"
            if (msg.contains("nonce", ignoreCase = true)) nonceManager.syncWithChain()
            log.error("[V3][{}] Falha no dispatch: {}", pair.id, msg)
            return DexSwapResult(success = false, revertReason = msg)
        }

        val txHash = response.transactionHash
            ?: return DexSwapResult(success = false, revertReason = "Sem txHash retornado pelo nó")

        // Polling de recibo
        val receipt = pollReceipt(txHash)
            ?: run {
                // Tx despachada mas não confirmou em tempo — pode ter sido minerada em paralelo.
                // Invalida cache de ETH para releitura do saldo real no próximo ciclo.
                wallet.invalidateEthBalanceCache(wallet.walletAddress)
                return DexSwapResult(
                    success = false, txHash = txHash,
                    revertReason = "Timeout aguardando recibo (${receiptMaxAttempts * RECEIPT_POLL_MS / 1000}s)"
                )
            }

        // Recibo obtido (sucesso ou revert) — gás foi consumido em ambos os casos.
        // Invalida o cache de ETH para alimentar a releitura do saldo real no próximo read.
        wallet.invalidateEthBalanceCache(wallet.walletAddress)

        if (receipt.status == "0x0") {
            log.error("[V3][{}] Transação reverteu on-chain. txHash={}", pair.id, txHash)
            return DexSwapResult(
                success = false, txHash = txHash,
                revertReason = "Revert on-chain",
                gasUsed = receipt.gasUsed?.toLong(),
            )
        }

        log.info("[V3][{}] Swap confirmado. txHash={} gasUsed={}", pair.id, txHash, receipt.gasUsed)

        // Calcula actualOutputAmount via delta de saldo pós-confirmação (DEX_BUY)
        val actualOutputAmount: BigDecimal? = when (direction) {
            TradeDirection.DEX_SELL -> amount // exactIn de base token → output é o amount de entrada
            TradeDirection.DEX_BUY  -> {
                if (balanceBefore != null) {
                    runCatching {
                        val balanceAfter = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
                        val deltaRaw = balanceAfter.subtract(balanceBefore)
                        BigDecimal(deltaRaw).divide(baseUnits, pair.baseToken.decimals, RoundingMode.HALF_UP)
                            .max(BigDecimal.ZERO)
                    }.getOrElse { ex ->
                        log.warn("[V3][{}] Falha ao calcular actualOutputAmount: {}", pair.id, ex.message)
                        null
                    }
                } else null
            }
        }

        return DexSwapResult(
            success            = true,
            txHash             = txHash,
            gasUsed            = receipt.gasUsed?.toLong(),
            actualOutputAmount = actualOutputAmount,
        )
    }

    // ─── DexSwapPort: fetchPrice ──────────────────────────────────────────────

    override fun fetchPrice(pair: PairConfig): BigDecimal? {
        val poolAddress = resolvePoolAddress(pair.baseToken.address, pair.quoteToken.address, pair.poolFee)
            ?: return null
        return fetchPriceFromPool(poolAddress, pair)
    }

    // ─── DexSwapPort: fetchLiquidity ──────────────────────────────────────────

    override fun fetchLiquidity(pair: PairConfig): BigInteger? {
        val poolAddress = resolvePoolAddress(pair.baseToken.address, pair.quoteToken.address, pair.poolFee)
            ?: return null
        return try {
            val calldata = "0x" + LIQUIDITY_SELECTOR.joinToString("") { "%02x".format(it) }
            val tx       = Transaction.createEthCallTransaction(null, poolAddress, calldata)
            val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
            if (response.hasError() || response.value.isNullOrEmpty()) return null
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) return null
            BigInteger(1, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyOfRange(0, 32))
        } catch (_: Exception) { null }
    }

    // ─── DexSwapPort: discoverPool ────────────────────────────────────────────

    override fun discoverPool(pair: PairConfig): PoolDiscovery? {
        for ((fee, tickSpacing) in KNOWN_FEE_TIERS) {
            val poolAddress = resolvePoolAddress(pair.baseToken.address, pair.quoteToken.address, fee)
                ?: continue
            val price = fetchPriceFromPool(poolAddress, pair) ?: continue
            return PoolDiscovery(feeTier = fee, tickSpacing = tickSpacing, price = price)
        }
        return null
    }

    // ─── DexSwapPort: fetchAllActivePrices ────────────────────────────────────

    override fun fetchAllActivePrices(pair: PairConfig): List<PoolPriceOffer> =
        KNOWN_FEE_TIERS.mapNotNull { (fee, tickSpacing) ->
            val poolAddress = resolvePoolAddress(pair.baseToken.address, pair.quoteToken.address, fee)
                ?: return@mapNotNull null
            val price = fetchPriceFromPool(poolAddress, pair) ?: return@mapNotNull null
            PoolPriceOffer(feeTier = fee, tickSpacing = tickSpacing, price = price)
        }

    // ─── DexSwapPort: checkBalance ────────────────────────────────────────────

    override fun checkBalance(
        pair:           PairConfig,
        direction:      TradeDirection,
        amount:         BigDecimal,
        dexPrice:       BigDecimal,
        ethBalance:     BigDecimal,
        preloadedBase:  BigDecimal?,
        preloadedQuote: BigDecimal?,
    ): Boolean {
        return try {
            // Usa V3_GAS_ESTIMATE (300k) em vez do TX_GAS_LIMIT_CAP (2M) para não superestimar
            // o custo de ETH: V3 exactInputSingle custa ~130-200k gas real.
            val gasCostEth = BigDecimal(V3_GAS_ESTIMATE.multiply(GAS_PRICE))
                .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            val ethReserve = gasCostEth.add(MIN_ETH_BUFFER)

            when (direction) {
                TradeDirection.DEX_SELL -> {
                    // V3 DEX_SELL: SwapRouter02 chama transferFrom(wallet, router, amountIn) no base token.
                    // Se não houver allowance, a simulação reverte — verificar aqui evita cycles perdidos.
                    val baseUnits      = BigDecimal.TEN.pow(pair.baseToken.decimals)
                    val requiredBaseRaw = amount.multiply(baseUnits).toBigInteger()
                    val baseAllowance   = wallet.getTokenAllowance(pair.baseToken.address, routerAddress)
                    if (baseAllowance < requiredBaseRaw) {
                        log.warn("SKIP[{}] {} sem aprovação no V3 Router (DEX_SELL): allowance={} necessário={}",
                            pair.id, pair.baseToken.symbol, baseAllowance, requiredBaseRaw)
                        return false
                    }
                    if (ethBalance < ethReserve) {
                        log.warn("SKIP[{}] ETH insuficiente para gás (V3 DEX_SELL): {} < {}",
                            pair.id, ethBalance.setScale(6), ethReserve.setScale(6))
                        return false
                    }
                }
                TradeDirection.DEX_BUY -> {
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
                        log.warn("SKIP[{}] USDC insuficiente (V3 DEX_BUY): precisa {} tem {}",
                            pair.id, requiredQuote.toPlainString(),
                            quoteBalance.setScale(2, RoundingMode.HALF_UP))
                        return false
                    }
                    val allowance = wallet.getTokenAllowance(pair.quoteToken.address, routerAddress)
                    if (allowance < requiredQuoteRaw) {
                        log.warn("SKIP[{}] USDC sem aprovação no V3 Router: allowance={} necessário={}",
                            pair.id, allowance, requiredQuoteRaw)
                        return false
                    }
                    if (ethBalance < ethReserve) {
                        log.warn("SKIP[{}] ETH insuficiente para gás (V3 DEX_BUY): {} < {}",
                            pair.id, ethBalance.setScale(6), ethReserve.setScale(6))
                        return false
                    }
                }
            }
            true
        } catch (ex: Exception) {
            log.error("[V3][{}] Erro ao verificar saldo pré-trade: {}", pair.id, ex.message)
            false
        }
    }

    // ─── Helpers privados ─────────────────────────────────────────────────────

    /**
     * Descobre o endereço da pool V3 via factory.getPool(tokenA, tokenB, fee).
     * Retorna null se a pool não existir (factory retorna zero address).
     *
     * Resultados positivos são memoizados em [poolAddressCache] — a factory V3 é
     * determinística e imutável, portanto uma resolução bem-sucedida pode ser reusada
     * indefinidamente. Endereços zero NÃO são cacheados, para que pools criadas
     * futuramente sejam descobertas no próximo ciclo.
     */
    internal fun resolvePoolAddress(tokenA: String, tokenB: String, fee: Int): String? {
        val key = cacheKey(tokenA, tokenB, fee)
        poolAddressCache[key]?.let { return it }
        return try {
            val calldata = buildGetPoolCalldata(tokenA, tokenB, fee)
            val tx       = Transaction.createEthCallTransaction(null, factoryAddress, calldata)
            val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
            if (response.hasError() || response.value.isNullOrEmpty()) return null
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) return null
            val addrHex = hex.substring(24, 64)  // últimos 20 bytes (address = 40 hex chars)
            val address = "0x$addrHex"
            // Endereço zero = pool não existe; NÃO cacheia para permitir redescoberta.
            if (address == "0x0000000000000000000000000000000000000000") {
                null
            } else {
                poolAddressCache[key] = address
                address
            }
        } catch (_: Exception) { null }
    }

    /**
     * Normaliza a chave do cache de pool: lowercase + ordem natural dos endereços para
     * garantir que (tokenA,tokenB,fee) e (tokenB,tokenA,fee) compartilhem a mesma entrada.
     */
    private fun cacheKey(tokenA: String, tokenB: String, fee: Int): Triple<String, String, Int> {
        val a = tokenA.lowercase()
        val b = tokenB.lowercase()
        return if (a <= b) Triple(a, b, fee) else Triple(b, a, fee)
    }

    /**
     * Lê sqrtPriceX96 via slot0() no contrato da pool V3 e converte para preço humano.
     */
    private fun fetchPriceFromPool(poolAddress: String, pair: PairConfig): BigDecimal? {
        return try {
            val calldata = "0x" + SLOT0_SELECTOR.joinToString("") { "%02x".format(it) }
            val tx       = Transaction.createEthCallTransaction(null, poolAddress, calldata)
            val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
            if (response.hasError() || response.value.isNullOrEmpty()) return null
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) return null

            val bytes        = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val sqrtPriceX96 = BigInteger(1, bytes.copyOfRange(0, 32))
            if (sqrtPriceX96 == BigInteger.ZERO) return null

            sqrtPriceToHuman(sqrtPriceX96, pair)
        } catch (_: Exception) { null }
    }

    /**
     * Converte sqrtPriceX96 para preço humano (USDC por base token).
     * Lógica idêntica ao PoolStateReader V4 — sqrtPriceX96 tem a mesma semântica em V3 e V4.
     */
    internal fun sqrtPriceToHuman(sqrtPriceX96: BigInteger, pair: PairConfig): BigDecimal {
        val twoPow96  = BigDecimal("79228162514264337593543950336")
        val sqrtRatio = BigDecimal(sqrtPriceX96).divide(twoPow96, 30, RoundingMode.HALF_UP)
        val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
        return if (pair.baseIsToken0)
            priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
        else
            pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)
    }

    /**
     * Codifica calldata para exactInputSingle((address,address,uint24,address,uint256,uint256,uint160)).
     * Layout ABI: [selector 4b][tokenIn 32b][tokenOut 32b][fee 32b][recipient 32b]
     *             [amountIn 32b][amountOutMinimum 32b][sqrtPriceLimitX96=0 32b]
     */
    internal fun encodeExactInputSingle(
        tokenIn:          String,
        tokenOut:         String,
        fee:              Int,
        recipient:        String,
        amountIn:         BigInteger,
        amountOutMinimum: BigInteger,
    ): String {
        val buf = ByteArray(4 + 7 * 32)
        EXACT_INPUT_SINGLE_SELECTOR.copyInto(buf, 0)

        fun writeAddress(hex: String, offset: Int) {
            hex.removePrefix("0x").lowercase().padStart(40, '0')
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                .copyInto(buf, offset + 12)  // address 20 bytes, right-aligned em slot 32
        }

        fun writeUint(value: BigInteger, offset: Int) {
            val raw = value.toByteArray().let {
                if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it
            }
            val len = minOf(raw.size, 32)
            raw.copyInto(buf, offset + 32 - len, raw.size - len, raw.size)
        }

        writeAddress(tokenIn,          4 +  0 * 32)
        writeAddress(tokenOut,         4 +  1 * 32)
        writeUint(fee.toLong().let { BigInteger.valueOf(it) }, 4 + 2 * 32)
        writeAddress(recipient,        4 +  3 * 32)
        writeUint(amountIn,            4 +  4 * 32)
        writeUint(amountOutMinimum,    4 +  5 * 32)
        // sqrtPriceLimitX96 = 0 → proteção via amountOutMinimum (slot 6 permanece zerado)

        return "0x" + buf.joinToString("") { "%02x".format(it) }
    }

    /**
     * Codifica calldata para factory.getPool(tokenA, tokenB, fee).
     */
    private fun buildGetPoolCalldata(tokenA: String, tokenB: String, fee: Int): String {
        val buf = ByteArray(4 + 3 * 32)
        GET_POOL_SELECTOR.copyInto(buf, 0)
        fun writeAddress(hex: String, offset: Int) {
            hex.removePrefix("0x").lowercase().padStart(40, '0')
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                .copyInto(buf, offset + 12)
        }
        writeAddress(tokenA, 4 +  0 * 32)
        writeAddress(tokenB, 4 +  1 * 32)
        var v = fee.toLong()
        for (i in 31 downTo 0) {
            buf[4 + 2 * 32 + i] = (v and 0xFF).toByte()
            v = v ushr 8
            if (v == 0L) break
        }
        return "0x" + buf.joinToString("") { "%02x".format(it) }
    }

    private fun pollReceipt(txHash: String): org.web3j.protocol.core.methods.response.TransactionReceipt? {
        for (attempt in 1..receiptMaxAttempts) {
            val opt = dispatchWeb3j.ethGetTransactionReceipt(txHash).send().transactionReceipt
            if (opt.isPresent) return opt.get()
            if (attempt < receiptMaxAttempts) Thread.sleep(RECEIPT_POLL_MS)
        }
        return null
    }

    private fun isRevertData(hex: String?): Boolean {
        val data = (hex ?: "").removePrefix("0x")
        return data.startsWith("08c379a0") || data.startsWith("4e487b71")
    }

    private fun decodeRevertReason(simResult: org.web3j.protocol.core.methods.response.EthCall): String {
        if (simResult.hasError()) return simResult.error?.message ?: "(erro RPC)"
        val data = (simResult.value ?: "").removePrefix("0x")
        return when {
            data.startsWith("08c379a0") && data.length >= 8 + 128 -> {
                try {
                    val strLen = data.substring(8 + 64, 8 + 128).toLong(16).toInt()
                    val strHex = data.substring(8 + 128, minOf(8 + 128 + strLen * 2, data.length))
                    "Error(\"${strHex.chunked(2).map { it.toInt(16).toChar() }.joinToString("")}\")"
                } catch (_: Exception) { "Error(decode falhou)" }
            }
            data.startsWith("4e487b71") -> "Panic(${data.substring(8, 72).toLong(16).toString(16)})"
            data.isEmpty()              -> "(sem dados de revert)"
            else                        -> "CustomError(0x${data.take(8).uppercase()})"
        }
    }

    /** Container interno para os parâmetros de swap calculados por direção. */
    private data class SwapParams(
        val tokenIn:          String,
        val tokenOut:         String,
        val amountIn:         BigInteger,
        val amountOutMinimum: BigInteger,
    )
}
