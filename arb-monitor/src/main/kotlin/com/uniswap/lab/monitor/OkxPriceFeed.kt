package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import com.uniswap.lab.core.monitor.PriceFeed
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Feed de preço CEX via WebSocket público da OKX.
 *
 * - Canal "tickers" para ETH-USDT, LINK-USDT, UNI-USDT
 * - Keep-alive: ping a cada 25s (resposta "pong" ignorada)
 * - Reconexão automática com backoff exponencial (5s → 60s)
 * - Guard de preço stale: [getLatestPriceFor] retorna null se tick > 30s atrás
 */
@Service
class OkxPriceFeed(
    @Value("\${arbitrage.multi-pair.extra-price-feed-products:}")
    private val extraProducts: String = "",
) : PriceFeed {

    private val log = LoggerFactory.getLogger(OkxPriceFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    /** Preços mais recentes indexados por instId (ex: "ETH-USDT"). */
    private val prices = ConcurrentHashMap<String, BigDecimal>()

    private val latestPrice: AtomicReference<BigDecimal?> = AtomicReference(null)

    /** Epoch ms do último tick recebido por produto — usado pelo stale guard. */
    private val lastPriceUpdateMsByProduct = ConcurrentHashMap<String, Long>()

    /** Callbacks invocados a cada tick recebido, indexados por instId (ex: "ETH-USDT"). */
    val onPriceUpdate: MutableMap<String, (BigDecimal) -> Unit> = mutableMapOf()

    @Volatile private var reconnectAttempt = 0
    @Volatile private var shuttingDown = false

    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "okx-ws-reconnect").also { it.isDaemon = true }
    }

    companion object {
        private val DEFAULT_PRODUCTS = listOf("ETH-USDT", "LINK-USDT", "UNI-USDT")
        private const val STALE_TIMEOUT_MS = 30_000L
        private const val MAX_RECONNECT_DELAY_MS = 60_000L
        private const val PING_INTERVAL_S = 25L
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    private val subscribedProducts: List<String> by lazy {
        val extras = extraProducts.split(",").map { it.trim() }.filter { it.isNotBlank() }
        (DEFAULT_PRODUCTS + extras).distinct()
    }

    @PostConstruct
    fun connect() {
        if (shuttingDown) return
        val request = Request.Builder()
            .url("wss://ws.okx.com:8443/ws/v5/public")
            .build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                val args = subscribedProducts.map { mapOf("channel" to "tickers", "instId" to it) }
                val subscribeMsg = mapper.writeValueAsString(mapOf("op" to "subscribe", "args" to args))
                ws.send(subscribeMsg)
                log.info("[PRICE FEED] OKX WebSocket conectado — inscrito em {}", subscribedProducts)

                // Keep-alive: OKX exige ping a cada 25s (timeout em ~30s sem ping)
                reconnectScheduler.scheduleWithFixedDelay(
                    { if (!shuttingDown) ws.send("""{"op":"ping"}""") },
                    PING_INTERVAL_S, PING_INTERVAL_S, TimeUnit.SECONDS,
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "pong") return  // resposta ao keep-alive — ignorar
                try {
                    val node = mapper.readTree(text)
                    if (node["event"] != null) return  // subscribed/error event
                    val instId = node["arg"]?.get("instId")?.asText() ?: return
                    val dataArr = node["data"] ?: return
                    val rawPrice = dataArr.firstOrNull()?.get("last")?.asText() ?: return
                    val price = BigDecimal(rawPrice)
                    prices[instId] = price
                    lastPriceUpdateMsByProduct[instId] = System.currentTimeMillis()
                    if (instId == "ETH-USDT") latestPrice.set(price)
                    onPriceUpdate[instId]?.invoke(price)
                } catch (ex: Exception) {
                    log.debug("[PRICE FEED] Frame ignorado: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[PRICE FEED] OKX WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[PRICE FEED] OKX WebSocket falhou: {} — reconectando.", t.message)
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

    override fun getLatestPrice(): BigDecimal? {
        val price = latestPrice.get() ?: return null
        val lastUpdate = lastPriceUpdateMsByProduct["ETH-USDT"] ?: return null
        val ageMs = System.currentTimeMillis() - lastUpdate
        if (ageMs > STALE_TIMEOUT_MS) {
            log.warn("[PRICE FEED] Preço OKX desatualizado há {} ms — ciclo pausado.", ageMs)
            return null
        }
        return price
    }

    override fun getLatestPriceFor(productId: String): BigDecimal? {
        val price = prices[productId] ?: return null
        val lastUpdate = lastPriceUpdateMsByProduct[productId] ?: return null
        val ageMs = System.currentTimeMillis() - lastUpdate
        if (ageMs > STALE_TIMEOUT_MS) {
            log.warn("[PRICE FEED] Preço {} desatualizado há {} ms — ciclo pausado.", productId, ageMs)
            return null
        }
        return price
    }

    private fun scheduleReconnect() {
        if (shuttingDown) return
        val delayMs = minOf(5_000L shl reconnectAttempt, MAX_RECONNECT_DELAY_MS)
        reconnectAttempt++
        log.info("[PRICE FEED] OKX reconexão #{} agendada em {} ms.", reconnectAttempt, delayMs)
        reconnectScheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }
}
