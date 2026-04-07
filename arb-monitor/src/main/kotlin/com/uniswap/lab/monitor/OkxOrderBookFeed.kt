package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.cex.BookLevel
import com.uniswap.lab.cex.OrderBookDepth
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
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Feed de order book (profundidade completa) via WebSocket público da OKX.
 *
 * - Canal "books": até 400 níveis de Bids e Asks por instrumento.
 * - Protocolo OKX: primeiro frame = snapshot completo (action="snapshot");
 *   frames seguintes = updates incrementais (action="update") aplicados ao cache.
 * - Keep-alive: ping a cada 25s (padrão OKX — timeout em ~30s sem ping).
 * - Reconexão automática com backoff exponencial (5s → 60s).
 * - Stale guard: [getOrderBook] retorna null se o último update tiver > [STALE_TIMEOUT_MS].
 *
 * Substitui a chamada REST [CexTradeClient.getOrderBookDepth] no hot-path do [ArbEngine.evaluate],
 * reduzindo a latência de 100-500ms para sub-milissegundo (leitura de cache em memória).
 *
 * Produtos subscritos: mesma lista de [OkxPriceFeed] — configurados via
 * [arbitrage.multi-pair.extra-price-feed-products] no application.yml.
 */
@Service
class OkxOrderBookFeed(
    @Value("\${arbitrage.multi-pair.extra-price-feed-products:}")
    private val extraProducts: String = "",
) {
    private val log    = LoggerFactory.getLogger(OkxOrderBookFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    /** Order books mais recentes indexados por instId (ex: "ETH-USDT"). */
    private val books = ConcurrentHashMap<String, OrderBookDepth>()

    /** Epoch ms do último update recebido por produto — usado pelo stale guard. */
    private val lastUpdateMs = ConcurrentHashMap<String, Long>()

    @Volatile private var reconnectAttempt = 0
    @Volatile private var shuttingDown     = false

    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "okx-book-reconnect").also { it.isDaemon = true }
    }

    companion object {
        private val DEFAULT_PRODUCTS       = listOf("ETH-USDT", "LINK-USDT", "UNI-USDT")
        private const val STALE_TIMEOUT_MS = 5_000L   // book stale após 5s (mais apertado que tickers)
        private const val MAX_RECONNECT_DELAY_MS = 60_000L
        private const val PING_INTERVAL_S  = 25L
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    private val subscribedProducts: List<String> by lazy {
        val extras = extraProducts.split(",").map { it.trim() }.filter { it.isNotBlank() }
        // Canal books5 suporta apenas instrumentos SPOT — instrumentos SWAP são excluídos.
        // Instrumentos PERP/SWAP continuam subscritos no OkxPriceFeed via canal tickers.
        (DEFAULT_PRODUCTS + extras).distinct().filterNot { it.endsWith("-SWAP") }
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
                // books5: snapshots completos de 5 níveis a cada atualização — sem protocolo
                // incremental. Evita corrupção de book causada por updates parciais (action="update")
                // que substituíam o book inteiro com apenas os níveis modificados.
                val args = subscribedProducts.map { mapOf("channel" to "books5", "instId" to it) }
                val subscribeMsg = mapper.writeValueAsString(mapOf("op" to "subscribe", "args" to args))
                ws.send(subscribeMsg)
                log.info("[ORDER BOOK FEED] OKX WebSocket conectado — inscrito em {}", subscribedProducts)

                reconnectScheduler.scheduleWithFixedDelay(
                    { if (!shuttingDown) ws.send("""{"op":"ping"}""") },
                    PING_INTERVAL_S, PING_INTERVAL_S, TimeUnit.SECONDS,
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "pong") return
                try {
                    val node = mapper.readTree(text)
                    if (node["event"] != null) return  // subscribed/error event
                    val instId = node["arg"]?.get("instId")?.asText() ?: return
                    val dataArr = node["data"] ?: return
                    val dataNode = dataArr.firstOrNull() ?: return

                    val bids = parseBookLevels(dataNode["bids"])
                    val asks = parseBookLevels(dataNode["asks"])

                    // OKX books: canal full-depth com updates incrementais
                    books[instId]     = OrderBookDepth(bids = bids, asks = asks)
                    lastUpdateMs[instId] = System.currentTimeMillis()
                } catch (ex: Exception) {
                    log.debug("[ORDER BOOK FEED] Frame ignorado: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[ORDER BOOK FEED] OKX WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[ORDER BOOK FEED] OKX WebSocket falhou: {} — reconectando.", t.message)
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

    /**
     * Retorna o order book em cache para o produto solicitado.
     *
     * Retorna null se:
     * - O produto ainda não recebeu nenhum frame (WebSocket recém-conectado).
     * - O último frame recebido foi há mais de [STALE_TIMEOUT_MS] ms (feed stale).
     *
     * Quando null é retornado, o [ArbEngine] deve usar o fallback REST ou pular o tick.
     */
    fun getOrderBook(instId: String): OrderBookDepth? {
        val updated = lastUpdateMs[instId] ?: return null
        val ageMs   = System.currentTimeMillis() - updated
        if (ageMs > STALE_TIMEOUT_MS) {
            log.warn("[ORDER BOOK FEED] Book {} desatualizado há {} ms — fallback necessário.", instId, ageMs)
            return null
        }
        return books[instId]
    }

    // ─── Private helpers ──────────────────────────────────────────────────────

    private fun parseBookLevels(node: com.fasterxml.jackson.databind.JsonNode?): List<BookLevel> {
        if (node == null || !node.isArray) return emptyList()
        return node.mapNotNull { level ->
            try {
                BookLevel(
                    price    = BigDecimal(level[0].asText()),
                    quantity = BigDecimal(level[1].asText()),
                )
            } catch (_: Exception) { null }
        }
    }

    private fun scheduleReconnect() {
        if (shuttingDown) return
        val delayMs = minOf(5_000L shl reconnectAttempt, MAX_RECONNECT_DELAY_MS)
        reconnectAttempt++
        log.info("[ORDER BOOK FEED] OKX reconexão #{} agendada em {} ms.", reconnectAttempt, delayMs)
        reconnectScheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }
}
