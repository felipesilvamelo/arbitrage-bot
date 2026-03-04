package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.core.engine.TransactionFactory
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

    /** Callback invocado a cada swap detectado on-chain com o novo preço ETH/USDC. */
    var onPriceUpdate: ((BigDecimal) -> Unit)? = null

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

        // Computa poolId e tópicos de filtragem uma vez por sessão de conexão.
        val poolIdBytes = txFactory.computePoolId(
            ETH_ADDRESS, USDC_ADDRESS, ethUsdcPoolFee, ethUsdcTickSpacing, POOL_HOOKS
        )
        val poolIdHex  = "0x" + poolIdBytes.joinToString("") { "%02x".format(it) }
        val swapTopic  = "0x" + Hash.sha3(SWAP_EVENT_SIG.toByteArray())
            .joinToString("") { "%02x".format(it) }

        log.info("[DEX-FEED] Conectando ao WebSocket: {}", wssUrl)
        log.info("[DEX-FEED] PoolManager={} | poolId={}", poolManagerAddress, poolIdHex)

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
                            "topics"  to listOf(swapTopic, poolIdHex),
                        )
                    )
                ))
                ws.send(msg)
                log.info("[DEX-FEED] Conectado — assinando pool ETH/USDC (poolId={})", poolIdHex)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)

                    // Resposta ao eth_subscribe (id=1) — confirma subscrição
                    if (node["id"]?.asInt() == 1 && node["result"] != null) {
                        log.info("[DEX-FEED] Assinado pool ETH/USDC (subscriptionId={})",
                            node["result"].asText())
                        return
                    }

                    // Notificação de log (eth_subscription)
                    val data = node["params"]?.get("result")?.get("data")?.asText() ?: return
                    val hex  = data.removePrefix("0x")

                    // Dados mínimos: 3 slots de 32 bytes (amount0 + amount1 + sqrtPriceX96)
                    if (hex.length < (SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT) * 2) return

                    val bytes        = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    val sqrtPriceX96 = BigInteger(
                        1, bytes.copyOfRange(SQRT_PRICE_OFFSET, SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT)
                    )
                    if (sqrtPriceX96 == BigInteger.ZERO) return

                    val sqrtRatio = BigDecimal(sqrtPriceX96)
                        .divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
                    val price = sqrtRatio.multiply(sqrtRatio)
                        .multiply(DECIMAL_ADJUSTMENT)
                        .setScale(2, RoundingMode.HALF_UP)

                    log.debug("[DEX-FEED] Swap detectado: sqrtPriceX96={} → preço={}", sqrtPriceX96, price)
                    latestPrice.set(price)
                    lastUpdateMs.set(System.currentTimeMillis())
                    onPriceUpdate?.invoke(price)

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
