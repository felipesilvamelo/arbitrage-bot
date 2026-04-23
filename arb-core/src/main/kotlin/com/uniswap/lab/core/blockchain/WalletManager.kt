package com.uniswap.lab.core.blockchain

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.tx.RawTransactionManager
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Gestor de carteira — responsabilidade única: saúde financeira da EOA e do Router.
 *
 * Centraliza todas as interações de leitura/escrita relacionadas à carteira:
 *  - Consulta de saldos (ETH nativo e ERC-20) para qualquer endereço
 *  - Consulta de allowances
 *  - Gestão de aprovações (ensureApprovals, ensureStartupApprovals)
 *  - Recuperação de fundos retidos no Router V2 (rescueRouterFunds, emergencyWithdraw)
 *
 * Consumido por [com.uniswap.lab.core.engine.ExecutionService] e
 * [com.uniswap.lab.core.engine.InventoryService], que delegam todas
 * as queries on-chain de carteira a esta classe.
 */
@Service
class WalletManager(
    private val web3j:           Web3j,
    private val credentials:     Credentials,
    private val routerV2Address: String,
) {
    private val log = LoggerFactory.getLogger(WalletManager::class.java)

    /** Endereço da EOA configurada — exposto para callers que precisam do endereço como String. */
    val walletAddress: String get() = credentials.address

    companion object {
        // ── Tokens (Base mainnet) ──────────────────────────────────────────────
        private const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"

        // ── Network ────────────────────────────────────────────────────────────
        private const val BASE_CHAIN_ID = 8453L
        private val GAS_PRICE = BigInteger.valueOf(100_000_000L)  // 0.1 gwei
        private val GAS_LIMIT = BigInteger.valueOf(2_000_000L)

        // ── Numeric ────────────────────────────────────────────────────────────
        private val WEI_PER_ETH    = BigDecimal("1e18")
        private val USDC_DECIMALS  = BigDecimal("1000000")         // 10^6
        private const val MAX_UINT256 =
            "115792089237316195423570985008687907853269984665640564039457584007913129639935"

        // ── Receipt polling ────────────────────────────────────────────────────
        private const val RECEIPT_MAX_ATTEMPTS   = 15
        private const val RECEIPT_POLL_INITIAL_MS = 500L   // primeiro delay; dobra até cap
        private const val RECEIPT_POLL_MAX_MS     = 5_000L // cap de backoff

        // ── Rescue thresholds ──────────────────────────────────────────────────
        /** Ignora resgate de USDC abaixo de $1,00 (poeira). */
        private val MIN_USDC_RESCUE_WEI = BigInteger.valueOf(1_000_000L)

        // ── Cache de saldo ETH por endereço ────────────────────────────────────
        // 120s: ETH nativo NÃO emite eventos Transfer (WalletStateFeed só cobre ERC-20),
        // portanto a invalidação em tempo real é feita nos recibos de tx despachadas
        // pela própria engine — ExecutionService e UniswapV3DexAdapter chamam
        // invalidateEthBalanceCache logo após pollReceipt (gás consumido = saldo mudou).
        // O TTL serve apenas como teto para cenários fora do hot-path (startup checks,
        // jobs periódicos); no hot-path, o cache é invalidado por tx.
        private const val ETH_BALANCE_CACHE_TTL_MS = 120_000L

        /**
         * TTL estendido para ERC20 (180s). O WalletStateFeed invalida o cache
         * via [invalidateErc20BalanceCache] a cada Transfer recebido. Em 180s,
         * no pior caso (WSS desconectado), recarrega via REST.
         */
        private const val ERC20_BALANCE_CACHE_TTL_MS = 180_000L

        // ── Cache de allowance ─────────────────────────────────────────────────
        /**
         * Threshold para considerar allowance "efetivamente infinito".
         * O bot sempre faz approve(MAX_UINT256); qualquer valor acima deste
         * threshold nunca será consumido e pode ser cacheado indefinidamente.
         */
        private val INFINITE_ALLOWANCE_THRESHOLD: BigInteger =
            BigInteger(MAX_UINT256).divide(BigInteger.TWO)
    }

    // ── Cache de saldo ETH por endereço ──────────────────────────────────────
    // Chave: endereço em lowercase. Valor: par (saldo, timestamp).
    private data class BalanceCacheEntry(val balance: BigInteger, val timestamp: Long)
    private val ethBalanceCache = ConcurrentHashMap<String, BalanceCacheEntry>()
    private val erc20BalanceCache = ConcurrentHashMap<String, BalanceCacheEntry>()

    // ── Cache de allowance (owner implícito = credentials.address) ────────────
    // Chave: "$tokenAddress:$spenderAddress" (ambos lowercase).
    // Allowance MAX_UINT256 nunca expira; demais entradas são usadas apenas
    // como otimização de ciclo e são re-verificadas a cada chamada.
    private val allowanceCache = ConcurrentHashMap<String, BigInteger>()

    // ─── Balance reads ────────────────────────────────────────────────────────

    /**
     * Saldo ETH nativo de [address] em wei (unidade mínima).
     * Aceita qualquer endereço — útil para verificar o Router além da EOA.
     *
     * Cache com TTL de [ETH_BALANCE_CACHE_TTL_MS] reduz chamadas `eth_getBalance`; a
     * invalidação precisa (definitiva) é feita nos pontos canônicos de mudança de saldo
     * (cada recibo de tx em [com.uniswap.lab.core.execution.ExecutionService] e no
     * `UniswapV3DexAdapter`) via [invalidateEthBalanceCache].
     *
     * Em caso de falha RPC após o cache expirar, retornamos o último valor conhecido (com
     * warn) em vez de lançar exceção — preserva o hot-path em cenários de degradação
     * transitória do endpoint. Se não houver cache (primeiro fetch), a exceção propaga.
     */
    fun getEthBalanceRaw(address: String): BigInteger {
        val key = address.lowercase()
        val now = System.currentTimeMillis()
        val cached = ethBalanceCache[key]
        if (cached != null && now - cached.timestamp < ETH_BALANCE_CACHE_TTL_MS) {
            return cached.balance
        }
        return try {
            val balance = web3j.ethGetBalance(address, DefaultBlockParameterName.LATEST).send().balance
            ethBalanceCache[key] = BalanceCacheEntry(balance, now)
            balance
        } catch (ex: Exception) {
            if (cached != null) {
                log.warn("[WALLET] Falha ao ler saldo ETH de {} (servindo cache stale): {}",
                    address, ex.message)
                cached.balance
            } else {
                throw ex
            }
        }
    }

    /**
     * Invalida o cache de saldo ETH de [address] (ou de todos os endereços se null).
     * Deve ser chamado após a confirmação on-chain de qualquer transação que altere o saldo.
     */
    fun invalidateEthBalanceCache(address: String? = null) {
        if (address == null) ethBalanceCache.clear()
        else ethBalanceCache.remove(address.lowercase())
    }

    /**
     * Saldo de um token ERC-20 para [address] na unidade mínima do token.
     * Aceita qualquer endereço — útil para verificar saldos no Router.
     *
     * O resultado é guardado num cache estendido que pode ser suplantado pelo WalletStateFeed via WSS.
     * Sem WSS logado, o TTL máximo impede obsolescência infinita.
     */
    fun getErc20BalanceRaw(tokenAddress: String, address: String): BigInteger {
        val key = "${tokenAddress.lowercase()}:${address.lowercase()}"
        val now = System.currentTimeMillis()
        val cached = erc20BalanceCache[key]
        if (cached != null && now - cached.timestamp < ERC20_BALANCE_CACHE_TTL_MS) {
            return cached.balance
        }

        val selector = Hash.sha3("balanceOf(address)".toByteArray()).copyOf(4)
        val ownerPad = address.removePrefix("0x").lowercase().padStart(64, '0')
        val calldata = "0x" + selector.joinToString("") { "%02x".format(it) } + ownerPad
        val tx       = Transaction.createEthCallTransaction(null, tokenAddress, calldata)
        val resp     = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (resp.hasError()) return BigInteger.ZERO
        val raw = resp.value?.removePrefix("0x")?.takeIf { it.isNotEmpty() } ?: return BigInteger.ZERO
        
        val balance = BigInteger(raw, 16)
        erc20BalanceCache[key] = BalanceCacheEntry(balance, now)
        return balance
    }

    /**
     * Invalida o cache ERC20 para obrigar re-leitura on-chain imediata.
     * Chamado quando um push recebido no `WalletStateFeed` notificar alteração.
     */
    fun invalidateErc20BalanceCache(tokenAddress: String, address: String) {
        val key = "${tokenAddress.lowercase()}:${address.lowercase()}"
        erc20BalanceCache.remove(key)
        log.debug("[WALLET] Cache invalidado via evento/Push para ERC20 {} (owner: {})", tokenAddress, address)
    }

    /**
     * Allowance de [credentials.address] para [spenderAddress] no token [tokenAddress].
     *
     * Resultado cacheado quando o allowance é "efetivamente infinito" (≥ MAX_UINT256/2),
     * o que é sempre o caso após [ensureApprovals] / [ensureStartupApprovals].
     * Allowances finitos não são cacheados — re-verificados a cada chamada.
     */
    fun getTokenAllowance(tokenAddress: String, spenderAddress: String): BigInteger {
        val key = "${tokenAddress.lowercase()}:${spenderAddress.lowercase()}"
        allowanceCache[key]?.let { cached -> return cached }

        val selector   = Hash.sha3("allowance(address,address)".toByteArray()).copyOf(4)
        val ownerPad   = credentials.address.removePrefix("0x").lowercase().padStart(64, '0')
        val spenderPad = spenderAddress.removePrefix("0x").lowercase().padStart(64, '0')
        val calldata   = "0x" + selector.joinToString("") { "%02x".format(it) } + ownerPad + spenderPad
        val tx         = Transaction.createEthCallTransaction(null, tokenAddress, calldata)
        val resp       = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (resp.hasError()) return BigInteger.ZERO
        val raw = resp.value?.removePrefix("0x")?.takeIf { it.isNotEmpty() } ?: return BigInteger.ZERO
        val allowance = BigInteger(raw, 16)
        if (allowance >= INFINITE_ALLOWANCE_THRESHOLD) {
            allowanceCache[key] = allowance
        }
        return allowance
    }

    /**
     * Invalida o cache de allowance para o par (token, spender).
     * Deve ser chamado após execução de um `approve` para forçar re-leitura on-chain.
     */
    fun invalidateAllowanceCache(tokenAddress: String, spenderAddress: String) {
        val key = "${tokenAddress.lowercase()}:${spenderAddress.lowercase()}"
        allowanceCache.remove(key)
    }

    // ─── Approval management ──────────────────────────────────────────────────

    /**
     * Verifica e garante allowance MAX_UINT256 para os tokens da watchlist padrão
     * no Router V2 (USDC, cbETH, AERO, DEGEN, VIRTUAL). Fire-and-forget (sem polling).
     *
     * Usar para re-verificação em runtime. Para o startup com confirmação on-chain,
     * usar [ensureStartupApprovals].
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

        val maxUint256  = BigInteger(MAX_UINT256)
        val threshold   = maxUint256.divide(BigInteger.TWO)
        val txManager   = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val approveData = buildApproveCalldata(maxUint256)

        log.info("[APPROVALS] Verificando allowances → Router V2 ({})", routerV2Address)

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
            if (resp.transactionHash != null)
                log.info("[APPROVALS] {} approve enviado: txHash={}", token.name, resp.transactionHash)
            else
                log.error("[APPROVALS] {} FALHA no approve: {}", token.name, resp.error?.message)
        }

        log.info("[APPROVALS] Verificação concluída.")
    }

    /**
     * Startup Fase 1 — verifica e envia aprovações para USDC,
     * aguardando confirmação on-chain (até 30 s por token).
     *
     * @return true se todas as aprovações foram confirmadas; false em caso de falha crítica.
     */
    fun ensureStartupApprovals(): Boolean {
        val maxUint256  = BigInteger(MAX_UINT256)
        val threshold   = maxUint256.divide(BigInteger.TWO)
        val txManager   = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val approveData = buildApproveCalldata(maxUint256)

        val tokens = listOf("USDC" to USDC_ADDRESS)

        var allApproved = true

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

        return allApproved
    }

    // ─── Startup approvals (multi-pair) ──────────────────────────────────────

    /**
     * Garante aprovação MAX_UINT256 para uma lista arbitrária de tokens no spender informado.
     * Versão genérica usada pelo [PairEngineConfig] para aprovar tokens em diferentes routers
     * (Router V2/V4 e SwapRouter02 V3).
     *
     * Aguarda confirmação on-chain (até 30 s por token).
     *
     * @param tokens          lista de pares (símbolo, endereço) dos tokens a aprovar
     * @param spenderAddress  endereço do contrato que receberá o allowance (router)
     * @return true se todos os tokens foram aprovados com sucesso
     */
    fun ensureStartupApprovalsForTokens(
        tokens: List<Pair<String, String>>,
        spenderAddress: String = routerV2Address,
    ): Boolean {
        val maxUint256  = BigInteger(MAX_UINT256)
        val threshold   = maxUint256.divide(BigInteger.TWO)
        val txManager   = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val approveData = buildApproveCalldata(maxUint256)

        log.info("[STARTUP][ALT] Verificando allowances para {} token(s) → spender={}",
            tokens.size, spenderAddress)

        var allApproved = true
        for ((name, address) in tokens) {
            val allowance = try {
                getTokenAllowance(address, spenderAddress)
            } catch (ex: Exception) {
                log.error("[STARTUP][ALT] Erro ao verificar allowance de {}: {}", name, ex.message)
                allApproved = false
                continue
            }

            if (allowance >= threshold) {
                log.info("[STARTUP][ALT] {} — allowance OK (spender={})", name, spenderAddress)
                continue
            }

            log.info("[STARTUP][ALT] {} — allowance insuficiente. Enviando approve(MAX_UINT256) → {}...",
                name, spenderAddress)
            val resp = try {
                txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, address, approveData, BigInteger.ZERO)
            } catch (ex: Exception) {
                log.error("[STARTUP][ALT] Erro ao enviar approve para {}: {}", name, ex.message)
                allApproved = false
                continue
            }

            val txHash = resp.transactionHash
            if (txHash == null) {
                log.error("[STARTUP][ALT] {} — approve falhou (sem txHash): {}", name, resp.error?.message)
                allApproved = false
                continue
            }

            val receipt = pollReceipt(txHash)
            when {
                receipt == null         -> log.warn("[STARTUP][ALT] {} — approve sem confirmação em 30s", name)
                receipt.status == "0x0" -> { log.error("[STARTUP][ALT] {} — approve reverteu", name); allApproved = false }
                else -> log.info("[STARTUP][ALT] {} aprovado → {} (txHash={})", name, spenderAddress, txHash)
            }
        }
        return allApproved
    }

    // ─── Router fund recovery ─────────────────────────────────────────────────

    /**
     * Startup Fase 2 — verifica e resgata fundos (USDC + ETH) retidos no Router V2.
     *
     * Ignora USDC abaixo de $1,00 (poeira). Aguarda confirmação on-chain via polling.
     * Idempotente: pode ser chamado a qualquer momento sem efeitos colaterais se o Router estiver limpo.
     */
    fun rescueRouterFunds() {
        val txManager = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)

        log.info("[STARTUP] Fase 2/2 — Verificando fundos retidos no Router V2 ({})...", routerV2Address)

        // ── USDC retido no Router ──────────────────────────────────────────────
        val routerUsdcWei = try {
            getErc20BalanceRaw(USDC_ADDRESS, routerV2Address)
        } catch (ex: Exception) {
            log.warn("[STARTUP] Erro ao verificar saldo USDC no Router V2: {}", ex.message)
            BigInteger.ZERO
        }

        when {
            routerUsdcWei >= MIN_USDC_RESCUE_WEI -> {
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
                        log.info("[STARTUP] {} USDC recuperados (txHash={})", humanUsdc, txHash)
                    else
                        log.error("[STARTUP] Resgate USDC falhou ou reverteu (txHash={})", txHash)
                } else {
                    log.error("[STARTUP] Falha ao enviar withdrawERC20(USDC): {}", resp.error?.message)
                }
            }
            routerUsdcWei > BigInteger.ZERO -> {
                val dust = BigDecimal(routerUsdcWei).divide(USDC_DECIMALS, 6, RoundingMode.HALF_UP)
                log.info("[STARTUP] USDC ignorado por ser inferior a \$1,00 ({} — poeira).", dust.toPlainString())
            }
            else -> log.info("[STARTUP] Router V2 sem USDC retido — OK")
        }

        // ── ETH nativo retido no Router ────────────────────────────────────────
        val routerEthWei = try {
            getEthBalanceRaw(routerV2Address)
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
                    log.info("[STARTUP] {} ETH recuperados (txHash={})", humanEth, txHash)
                else
                    log.error("[STARTUP] Resgate ETH falhou ou reverteu (txHash={})", txHash)
            } else {
                log.error("[STARTUP] Falha ao enviar withdrawETH(): {}", resp.error?.message)
            }
        } else {
            log.info("[STARTUP] Router V2 sem ETH nativo retido — OK")
        }
    }

    /**
     * Resgata um token ERC-20 específico retido no Router V2 via `withdrawERC20(address,uint256)`.
     * Fire-and-forget — não aguarda recibo.
     */
    fun requestEmergencyWithdraw(tokenAddress: String) {
        val routerBalance = getErc20BalanceRaw(tokenAddress, routerV2Address)
        if (routerBalance == BigInteger.ZERO) {
            log.info("[EMERGENCY] Router V2 sem saldo retido para {} — nada a resgatar.", tokenAddress)
            return
        }
        val decimals     = if (tokenAddress.equals(USDC_ADDRESS, ignoreCase = true)) USDC_DECIMALS else WEI_PER_ETH
        val humanBalance = BigDecimal(routerBalance).divide(decimals, 6, RoundingMode.HALF_UP)
        log.warn("[EMERGENCY] Iniciando resgate ERC-20: {} retidos em {}.", humanBalance.toPlainString(), tokenAddress)

        val selector  = Hash.sha3("withdrawERC20(address,uint256)".toByteArray()).copyOf(4)
        val tokenPad  = tokenAddress.removePrefix("0x").lowercase().padStart(64, '0')
        val amountPad = routerBalance.toString(16).padStart(64, '0')
        val calldata  = "0x" + selector.joinToString("") { "%02x".format(it) } + tokenPad + amountPad

        val txManager = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)
        val response  = txManager.sendTransaction(GAS_PRICE, GAS_LIMIT, routerV2Address, calldata, BigInteger.ZERO)
        if (response.transactionHash != null)
            log.info("[EMERGENCY] withdrawERC20 enviado: txHash={} | raw={} | token={}",
                response.transactionHash, routerBalance.toString(), tokenAddress)
        else
            log.error("[EMERGENCY] Falha ao enviar withdrawERC20: {}", response.error?.message)
    }

    /**
     * Resgate completo do Router V2: USDC (via `withdrawERC20`) + ETH nativo (via `withdrawETH`).
     *
     * Ambas as funções são protegidas por `onlyOwner` — apenas [credentials] pode executar.
     *
     * Nota sobre o Router V1:
     *   Créditos ERC-6909 no PoolManager associados ao V1 são irrecuperáveis via V2.
     *   O único caminho seria re-deployar código com função de resgate no mesmo endereço
     *   — impossível para contratos não-proxy.
     */
    fun emergencyWithdraw() {
        val txManager = RawTransactionManager(web3j, credentials, BASE_CHAIN_ID)

        // ── USDC ──────────────────────────────────────────────────────────────
        val usdcBalance = getErc20BalanceRaw(USDC_ADDRESS, routerV2Address)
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
        val ethBalanceWei = getEthBalanceRaw(routerV2Address)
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

    // ─── Private helpers ──────────────────────────────────────────────────────

    /**
     * Constrói o calldata ABI-encoded de `approve(address,uint256)` para [routerV2Address]
     * com [amount] como argumento.
     */
    private fun buildApproveCalldata(amount: BigInteger): String {
        val sel        = Hash.sha3("approve(address,uint256)".toByteArray()).copyOf(4)
        val spenderPad = routerV2Address.removePrefix("0x").lowercase().padStart(64, '0')
        val amountPad  = amount.toString(16).padStart(64, '0')
        return "0x" + sel.joinToString("") { "%02x".format(it) } + spenderPad + amountPad
    }

    /**
     * Aguarda recibo de [txHash] com backoff exponencial (500 ms → 1 s → 2 s → … → 5 s).
     * Máximo de [RECEIPT_MAX_ATTEMPTS] tentativas (~40 s worst-case vs 30 s com delay fixo).
     */
    private fun pollReceipt(txHash: String): TransactionReceipt? {
        var delay = RECEIPT_POLL_INITIAL_MS
        for (attempt in 1..RECEIPT_MAX_ATTEMPTS) {
            val opt = web3j.ethGetTransactionReceipt(txHash).send().transactionReceipt
            if (opt.isPresent) return opt.get()
            log.debug("[WALLET] Aguardando confirmação txHash={} tentativa={}/{} próximo={}ms",
                txHash, attempt, RECEIPT_MAX_ATTEMPTS, delay)
            if (attempt < RECEIPT_MAX_ATTEMPTS) {
                Thread.sleep(delay)
                delay = minOf(delay * 2, RECEIPT_POLL_MAX_MS)
            }
        }
        return null
    }
}
