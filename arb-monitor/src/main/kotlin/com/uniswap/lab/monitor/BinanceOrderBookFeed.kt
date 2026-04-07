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
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Feed de order book (profundidade 20 níveis) via WebSocket público da Binance.
 *
 * - Stream: `<symbol>@depth20@100ms` — 20 melhores Bids e 20 melhores Asks, atualizado a 100ms.
 * - Protocolo Binance: cada frame é snapshot completo (sem updates incrementais no depth20).
 * - Stale guard: [getOrderBook] retorna null se o último update tiver > [STALE_TIMEOUT_MS].
 * - Reconexão automática com backoff exponencial (5s → 60s).
 *
 * Substitui a chamada REST no hot-path para pares com [PairConfig.cexSecondaryExchange] = "BINANCE",
 * reduzindo latência de 100-500ms para sub-milissegundo (leitura de cache em memória).
 *
 * Instanciado condicionalmente via [PairEngineConfig] apenas quando há pares com
 * `cex_secondary_exchange = 'BINANCE'` e `arbitrage.exchanges.binance.enabled = true`.
 */
class BinanceOrderBookFeed(
    symbols: List<String>,
) {
    /** Lista mutável de símbolos — permite adição dinâmica via [addSymbolsAndReconnect]. */
    private val activeSymbols: MutableList<String> = symbols.toMutableList()
    private val log    = LoggerFactory.getLogger(BinanceOrderBookFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    /** Order books mais recentes indexados por symbol (ex: "UNIUSDT"). */
    private val books = ConcurrentHashMap<String, OrderBookDepth>()

    /** Epoch ms do último update recebido por symbol — usado pelo stale guard. */
    private val lastUpdateMs = ConcurrentHashMap<String, Long>()

    @Volatile private var reconnectAttempt = 0
    @Volatile private var shuttingDown     = false

    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "binance-book-reconnect").also { it.isDaemon = true }
    }

    companion object {
        private const val BASE_WS_URL         = "wss://stream.binance.com:9443/ws"
        private const val STALE_TIMEOUT_MS     = 5_000L
        private const val MAX_RECONNECT_DELAY_MS = 60_000L
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    @PostConstruct
    fun connect() {
        if (activeSymbols.isEmpty() || shuttingDown) return

        // Binance combined stream: /stream?streams=uni@depth20@100ms/link@depth20@100ms
        val streamParam = activeSymbols.joinToString("/") { "${it.lowercase()}@depth20@100ms" }
        val url = if (activeSymbols.size == 1)
            "$BASE_WS_URL/${activeSymbols[0].lowercase()}@depth20@100ms"
        else
            "wss://stream.binance.com:9443/stream?streams=$streamParam"

        val request = Request.Builder().url(url).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                log.info("[ORDER BOOK FEED] Binance WebSocket conectado — inscrito em {}", activeSymbols)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)
                    // Combined stream wraps payload in {"stream":"...", "data":{...}}
                    val dataNode = if (node.has("data")) node["data"] else node
                    val bids = parseBookLevels(dataNode["bids"])
                    val asks = parseBookLevels(dataNode["asks"])

                    // Extrair symbol do stream name ou do campo "s" no payload
                    val streamName = node["stream"]?.asText()
                    val symbol = if (streamName != null) {
                        // "uniusdt@depth20@100ms" → "UNIUSDT"
                        streamName.substringBefore("@").uppercase()
                    } else {
                        // Single stream: usar o único symbol registrado
                        activeSymbols.firstOrNull() ?: return
                    }

                    books[symbol]        = OrderBookDepth(bids = bids, asks = asks)
                    lastUpdateMs[symbol] = System.currentTimeMillis()
                } catch (ex: Exception) {
                    log.debug("[ORDER BOOK FEED] Binance frame ignorado: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[ORDER BOOK FEED] Binance WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[ORDER BOOK FEED] Binance WebSocket falhou: {} — reconectando.", t.message)
                if (!shuttingDown) scheduleReconnect()
            }
        })
    }

    /**
     * Adiciona novos símbolos ao feed e reconecta o WebSocket incluindo todos os streams.
     *
     * Thread-safe: sincronizado para evitar reconexões simultâneas.
     * Símbolos já presentes são ignorados (idempotente).
     *
     * Chamado pelo [com.uniswap.lab.app.config.PairEngineConfig] durante hot-reload
     * quando um novo par Binance é descoberto pelo Bot Caçador.
     */
    @Synchronized
    fun addSymbolsAndReconnect(newSymbols: List<String>) {
        val toAdd = newSymbols
            .map { it.uppercase() }
            .filter { sym -> activeSymbols.none { it.uppercase() == sym } }
        if (toAdd.isEmpty()) return

        activeSymbols.addAll(toAdd)
        log.info("[HOT-RELOAD][ORDER BOOK FEED] Adicionando símbolos Binance: {} — reconectando (total: {})",
            toAdd, activeSymbols)

        // Fecha o socket atual graciosamente antes de reconectar com os novos símbolos
        socket?.close(1000, "Hot-reload com novos símbolos")
        // O onClosing/onFailure dispara scheduleReconnect() — mas como não estamos shuttingDown,
        // o reconnect usará activeSymbols atualizado via connect()
    }

    @PreDestroy
    fun disconnect() {
        shuttingDown = true
        reconnectScheduler.shutdown()
        socket?.close(1000, "Application shutdown")
        client.dispatcher.executorService.shutdown()
    }

    /**
     * Retorna o order book em cache para o symbol solicitado.
     *
     * Retorna null se:
     * - O symbol ainda não recebeu nenhum frame (WebSocket recém-conectado).
     * - O último frame recebido foi há mais de [STALE_TIMEOUT_MS] ms (feed stale).
     */
    fun getOrderBook(symbol: String): OrderBookDepth? {
        val updated = lastUpdateMs[symbol.uppercase()] ?: return null
        val ageMs   = System.currentTimeMillis() - updated
        if (ageMs > STALE_TIMEOUT_MS) {
            log.warn("[ORDER BOOK FEED] Binance book {} desatualizado há {} ms.", symbol, ageMs)
            return null
        }
        return books[symbol.uppercase()]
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
        log.info("[ORDER BOOK FEED] Binance reconexão #{} agendada em {} ms.", reconnectAttempt, delayMs)
        reconnectScheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }
}
