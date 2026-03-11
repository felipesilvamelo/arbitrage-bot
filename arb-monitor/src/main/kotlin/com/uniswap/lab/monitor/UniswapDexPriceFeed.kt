package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.core.execution.TransactionFactory
import com.uniswap.lab.domain.models.PairConfig
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.web3j.crypto.Hash
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Feed de preço DEX via eth_subscribe("logs") sobre WebSocket RPC (Alchemy / QuickNode).
 *
 * Assina o evento Swap do PoolManager V4 filtrado pelo poolId do par ETH/USDC.
 * A cada swap on-chain, decodifica sqrtPriceX96 do calldata do log e converte
 * para preço ETH/USDC, notificando [onPriceUpdate].
 *
 * A URL WebSocket é derivada automaticamente de [rpcUrl] (BASE_RPC_URL):
 *   https:// → wss://    http:// → ws://
 * Providers Alchemy e QuickNode expõem o mesmo path para HTTP e WSS.
 *
 * - Preço armazenado em [AtomicReference] — zero eth_call no hot-path
 * - Guard de stale: [isStale] detecta feed inativo (padrão 30 s)
 * - Reconexão automática com backoff exponencial (5 s → 60 s)
 * - Desativado graciosamente se [rpcUrl] estiver em branco
 */
@Component
class UniswapDexPriceFeed(
    @Value("\${blockchain.rpc-url:}")
    private val rpcUrl: String,
    @Value("\${blockchain.pool-manager-address:0x498581ff718922c3f8e6a244956af099b2652b2b}")
    private val poolManagerAddress: String,
    @Value("\${arbitrage.eth-usdc.pool-fee:500}")
    private val ethUsdcPoolFee: Int,
    @Value("\${arbitrage.eth-usdc.pool-tick-spacing:10}")
    private val ethUsdcTickSpacing: Int,
    private val txFactory: TransactionFactory,
) {
    private val log    = LoggerFactory.getLogger(UniswapDexPriceFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    private val latestPrice  = AtomicReference<BigDecimal>(BigDecimal.ZERO)
    private val lastUpdateMs = AtomicLong(0L)

    /** Callback invocado a cada swap ETH/USDC detectado on-chain com o novo preço. */
    var onPriceUpdate: ((BigDecimal) -> Unit)? = null

    // ── Suporte multi-pool (pares alt) ────────────────────────────────────────
    private val altPrices       = ConcurrentHashMap<String, BigDecimal>() // poolIdHex → preço
    private val altLastUpdate   = ConcurrentHashMap<String, Long>()       // poolIdHex → timestamp
    private val altPoolIdToPair = ConcurrentHashMap<String, PairConfig>() // poolIdHex → par
    private val pairIdToPoolId  = ConcurrentHashMap<String, String>()     // pair.id   → poolIdHex

    @Volatile private var currentEthPoolIdHex = ""

    @Volatile private var reconnectAttempt = 0
    @Volatile private var shuttingDown     = false
    @Volatile private var socket: WebSocket? = null

    private val reconnectScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dex-ws-reconnect").also { it.isDaemon = true }
        }

    companion object {
        // Tokens ETH/USDC — Base mainnet, ordenados (ETH = 0x000...000 é currency0)
        private const val ETH_ADDRESS  = "0x0000000000000000000000000000000000000000"
        private const val USDC_ADDRESS = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
        private const val POOL_HOOKS   = "0x0000000000000000000000000000000000000000"

        // Uniswap V4 Swap event signature (PoolManager):
        // event Swap(PoolId indexed id, address indexed sender,
        //            int128 amount0, int128 amount1,
        //            uint160 sqrtPriceX96, uint128 liquidity, int24 tick, uint24 fee)
        private const val SWAP_EVENT_SIG =
            "Swap(bytes32,address,int128,int128,uint160,uint128,int24,uint24)"

        // Layout de data do evento Swap (parâmetros não-indexed, ABI-encoded):
        //   bytes  0–31 : int128 amount0    (slot 32 bytes, sign-extended)
        //   bytes 32–63 : int128 amount1    (slot 32 bytes, sign-extended)
        //   bytes 64–95 : uint160 sqrtPriceX96  ← decodificamos aqui
        private const val SQRT_PRICE_OFFSET = 64
        private const val SQRT_PRICE_SLOT   = 32

        // Conversão sqrtPriceX96 → preço ETH/USDC
        // price = (sqrtPriceX96 / 2^96)^2  × 10^12  (ajuste 18−6 casas decimais)
        private val TWO_POW_96         = BigDecimal("79228162514264337593543950336")
        private val DECIMAL_ADJUSTMENT = BigDecimal("1000000000000")  // 10^12

        private const val MAX_RECONNECT_DELAY_MS = 60_000L
        const val STALE_TIMEOUT_MS               = 30_000L
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** Retorna o preço ETH/USDC mais recente capturado via Swap on-chain. */
    fun latestPrice(): BigDecimal = latestPrice.get()

    /** Retorna true se o último swap foi há mais de [maxAgeMs] ms (ou feed nunca recebeu dados). */
    fun isStale(maxAgeMs: Long = STALE_TIMEOUT_MS): Boolean =
        System.currentTimeMillis() - lastUpdateMs.get() > maxAgeMs

    @PostConstruct
    fun connect() {
        if (shuttingDown) return
        if (rpcUrl.isBlank()) {
            log.warn("[DEX-FEED] blockchain.rpc-url não configurado — feed DEX via WebSocket desativado.")
            return
        }

        // Deriva URL WebSocket do RPC HTTP: https:// → wss://, http:// → ws://
        val wssUrl = rpcUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://",  "ws://")

        // Pool ETH/USDC — sempre incluído
        val poolIdBytes = txFactory.computePoolId(
            ETH_ADDRESS, USDC_ADDRESS, ethUsdcPoolFee, ethUsdcTickSpacing, POOL_HOOKS
        )
        val poolIdHex  = "0x" + poolIdBytes.joinToString("") { "%02x".format(it) }
        currentEthPoolIdHex = poolIdHex

        val swapTopic  = "0x" + Hash.sha3(SWAP_EVENT_SIG.toByteArray())
            .joinToString("") { "%02x".format(it) }

        // Todos os pool IDs a assinar: ETH/USDC + pares alt registrados (filtro OR no topics[1])
        val allPoolIds = listOf(poolIdHex) + altPoolIdToPair.keys.toList()

        log.info("[DEX-FEED] Conectando ao WebSocket: {}", wssUrl)
        log.info("[DEX-FEED] PoolManager={} | pools={}", poolManagerAddress, allPoolIds)

        val request = Request.Builder().url(wssUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                val msg = mapper.writeValueAsString(mapOf(
                    "id"      to 1,
                    "jsonrpc" to "2.0",
                    "method"  to "eth_subscribe",
                    "params"  to listOf(
                        "logs",
                        mapOf(
                            "address" to poolManagerAddress,
                            // Array de pool IDs → Alchemy/QuickNode aplica filtro OR em topics[1]
                            "topics"  to listOf(swapTopic, allPoolIds),
                        )
                    )
                ))
                ws.send(msg)
                log.info("[DEX-FEED] Conectado — assinando {} pool(s): {}", allPoolIds.size, allPoolIds)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)

                    // Resposta ao eth_subscribe (id=1) — confirma subscrição
                    if (node["id"]?.asInt() == 1 && node["result"] != null) {
                        log.info("[DEX-FEED] Assinado {} pool(s) (subscriptionId={})",
                            allPoolIds.size, node["result"].asText())
                        return
                    }

                    // Notificação de log (eth_subscription)
                    val result = node["params"]?.get("result") ?: return
                    val data   = result["data"]?.asText() ?: return
                    val hex    = data.removePrefix("0x")

                    // Dados mínimos: 3 slots de 32 bytes (amount0 + amount1 + sqrtPriceX96)
                    if (hex.length < (SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT) * 2) return

                    val bytes        = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    val sqrtPriceX96 = BigInteger(
                        1, bytes.copyOfRange(SQRT_PRICE_OFFSET, SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT)
                    )
                    if (sqrtPriceX96 == BigInteger.ZERO) return

                    val sqrtRatio = BigDecimal(sqrtPriceX96)
                        .divide(TWO_POW_96, 30, RoundingMode.HALF_UP)

                    // Identifica o par pelo poolId (topics[1] = parâmetro indexed do evento Swap)
                    val incomingPoolId = result["topics"]?.get(1)?.asText()

                    if (incomingPoolId == null || incomingPoolId == currentEthPoolIdHex) {
                        // ── ETH/USDC — caminho original ──────────────────────
                        val price = sqrtRatio.multiply(sqrtRatio)
                            .multiply(DECIMAL_ADJUSTMENT)
                            .setScale(2, RoundingMode.HALF_UP)
                        log.debug("[DEX-FEED] Swap ETH/USDC: sqrtPriceX96={} → preço={}", sqrtPriceX96, price)
                        latestPrice.set(price)
                        lastUpdateMs.set(System.currentTimeMillis())
                        onPriceUpdate?.invoke(price)
                    } else {
                        // ── Par alt — fórmula genérica via PairConfig ─────────
                        val pair     = altPoolIdToPair[incomingPoolId] ?: return
                        val priceRaw = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
                        val price    = if (pair.baseIsToken0)
                            priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
                        else
                            pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)
                        log.debug("[DEX-FEED][{}] Swap: sqrtPriceX96={} → preço={}", pair.id, sqrtPriceX96, price)
                        altPrices[incomingPoolId]     = price
                        altLastUpdate[incomingPoolId] = System.currentTimeMillis()
                    }

                } catch (ex: Exception) {
                    log.debug("[DEX-FEED] Frame ignorado: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[DEX-FEED] WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[DEX-FEED] Falha no WebSocket: {} — reconectando.", t.message)
                if (!shuttingDown) scheduleReconnect()
            }
        })
    }

    @PreDestroy
    fun disconnect() {
        shuttingDown = true
        reconnectScheduler.shutdown()
        socket?.close(1000, "Application shutdown")
        client.dispatcher.executorService.shutdown()
    }

    // ─── Multi-pool API ────────────────────────────────────────────────────────

    /**
     * Registra pares alt e reconecta o WebSocket incluindo os novos pool IDs na assinatura.
     *
     * Deve ser chamado por [com.uniswap.lab.app.config.PairEngineConfig] após instanciar os engines.
     * O pool ETH/USDC continua sendo assinado independentemente — não precisa ser passado aqui.
     */
    fun registerAltPairs(pairs: List<PairConfig>) {
        if (pairs.isEmpty()) return
        pairs.forEach { pair ->
            val c0 = if (pair.baseIsToken0) pair.baseToken.address else pair.quoteToken.address
            val c1 = if (pair.baseIsToken0) pair.quoteToken.address else pair.baseToken.address
            val poolIdBytes = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
            val poolIdHex   = "0x" + poolIdBytes.joinToString("") { "%02x".format(it) }
            altPoolIdToPair[poolIdHex] = pair
            pairIdToPoolId[pair.id]    = poolIdHex
            log.info("[DEX-FEED] Par alt registrado: {} → poolId={}", pair.id, poolIdHex)
        }
        reconnect()
    }

    /**
     * Preço mais recente de um par alt capturado via Swap on-chain (WebSocket cache).
     * Retorna null se nenhum swap foi recebido ainda para este par (pool de baixa atividade).
     * Nesse caso, o caller deve fazer fallback para [ExecutionService.fetchDexPrice].
     */
    fun latestPriceFor(pair: PairConfig): BigDecimal? {
        val poolIdHex = pairIdToPoolId[pair.id] ?: return null
        if (isStaleFor(pair)) return null   // força fallback RPC se pool parou de emitir swaps
        return altPrices[poolIdHex]?.takeIf { it > BigDecimal.ZERO }
    }

    /**
     * true se o feed do par alt está stale (sem swap há mais de [maxAgeMs] ms ou nunca recebido).
     */
    fun isStaleFor(pair: PairConfig, maxAgeMs: Long = STALE_TIMEOUT_MS): Boolean {
        val poolIdHex = pairIdToPoolId[pair.id] ?: return true
        val last      = altLastUpdate[poolIdHex] ?: return true
        return System.currentTimeMillis() - last > maxAgeMs
    }

    /** Fecha o socket atual e reabre com a lista de pool IDs atualizada. */
    private fun reconnect() {
        if (shuttingDown) return
        socket?.close(1000, "Reconnecting with updated pool list")
        socket = null
        connect()
    }

    // ─── Reconexão com backoff exponencial ────────────────────────────────────

    private fun scheduleReconnect() {
        if (shuttingDown) return
        if (rpcUrl.isBlank()) return
        val delayMs = minOf(5_000L shl reconnectAttempt, MAX_RECONNECT_DELAY_MS)
        reconnectAttempt++
        log.info("[DEX-FEED] Reconectando em {} ms (tentativa #{}).", delayMs, reconnectAttempt)
        reconnectScheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }
}
