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
import org.springframework.stereotype.Service
import com.uniswap.lab.core.monitor.PriceFeed
import org.springframework.beans.factory.annotation.Value
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Feed de preço CEX via WebSocket público da Coinbase.
 *
 * - Preço ETH-USD (exchange WebSocket) armazenado em [AtomicReference] — zero RPC no hot-path
 * - Reconexão automática em caso de falha, com backoff exponencial (5 s → 60 s)
 * - Guard de preço stale: [getLatestPrice] retorna null se o último tick foi
 *   recebido há mais de [STALE_TIMEOUT_MS] ms, forçando o loop a aguardar feed saudável
 * - Lista de produtos configurável via YAML (arbitrage.multi-pair.price-feed-products)
 */
@Service
class CoinbasePriceFeed(
    /**
     * Produtos adicionais a subscrever além da lista padrão (ETH-USD, CBETH-USD, LINK-USD).
     * Configurado via `arbitrage.multi-pair.extra-price-feed-products` no YAML.
     */
    @Value("\${arbitrage.multi-pair.extra-price-feed-products:}")
    private val extraProducts: String = "",
) : PriceFeed {

    private val log = LoggerFactory.getLogger(CoinbasePriceFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    /** Preços mais recentes indexados por product_id (ex: "ETH-USD"). */
    private val prices = ConcurrentHashMap<String, BigDecimal>()

    // Mantido para retrocompatibilidade com o EthArbEngine.evaluate()
    private val latestPrice: AtomicReference<BigDecimal?> = AtomicReference(null)

    /** Epoch ms do último tick recebido — usado pelo stale guard. */
    private val lastPriceUpdateMs = AtomicLong(0L)

    /** Callback invocado a cada tick ETH-USD recebido do WebSocket Coinbase. */
    var onPriceUpdate: ((BigDecimal) -> Unit)? = null

    /** Conta tentativas consecutivas de reconexão para backoff exponencial. */
    @Volatile private var reconnectAttempt = 0

    /** Sinaliza shutdown limpo para suprimir reconexões desnecessárias. */
    @Volatile private var shuttingDown = false

    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ws-reconnect").also { it.isDaemon = true }
    }

    companion object {
        /**
         * Produtos padrão subscritos sempre — inclui os pares suportados (LINK, cbETH)
         * para que os preços estejam disponíveis quando os engines forem ativados.
         */
        private val DEFAULT_PRODUCTS = listOf("ETH-USD", "CBETH-USD", "LINK-USD", "UNI-USD", "ENA-USD")

        /** Preço mais antigo que este limiar é descartado — força skip do ciclo de avaliação. */
        private const val STALE_TIMEOUT_MS = 30_000L   // 30 s

        /** Delay máximo entre tentativas de reconexão. */
        private const val MAX_RECONNECT_DELAY_MS = 60_000L  // 60 s
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)  // keep-alive para WebSocket
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    /**
     * Lista final de produtos subscritos: padrão + extras configurados via YAML.
     * Calculado uma vez ao startup (lazy) para evitar parsing repetido.
     */
    private val subscribedProducts: List<String> by lazy {
        val extras = extraProducts.split(",").map { it.trim() }.filter { it.isNotBlank() }
        (DEFAULT_PRODUCTS + extras).distinct()
    }

    @PostConstruct
    fun connect() {
        if (shuttingDown) return
        val request = Request.Builder()
            .url("wss://ws-feed.exchange.coinbase.com")
            .build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0  // reset backoff em conexão bem-sucedida
                val subscribeMsg = mapper.writeValueAsString(mapOf(
                    "type" to "subscribe",
                    "channels" to listOf(
                        mapOf("name" to "ticker", "product_ids" to subscribedProducts)
                    )
                ))
                ws.send(subscribeMsg)
                log.info("[PRICE FEED] WebSocket conectado — inscrito em {}", subscribedProducts)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)
                    if (node["type"]?.asText() != "ticker") return
                    val productId = node["product_id"]?.asText() ?: return
                    node["price"]?.asText()?.let { raw ->
                        val price = BigDecimal(raw)
                        prices[productId] = price
                        if (productId == "ETH-USD") {
                            latestPrice.set(price)
                            lastPriceUpdateMs.set(System.currentTimeMillis())
                            onPriceUpdate?.invoke(price)
                        }
                    }
                } catch (ex: Exception) {
                    log.debug("[PRICE FEED] Frame ignorado: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[PRICE FEED] WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                // Reconecta apenas em fechamentos não-intencionais
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[PRICE FEED] Falha no WebSocket: {} — reconectando.", t.message)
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
     * Retorna o preço ETH-USD mais recente do WebSocket exchange, ou null se:
     *  - O feed ainda não recebeu nenhum tick, OU
     *  - O último tick foi recebido há mais de [STALE_TIMEOUT_MS] ms
     *
     * Retornar null força [EthArbEngine.evaluate] a pular o ciclo em vez de
     * operar com um preço desatualizado de minutos ou horas atrás.
     */
    override fun getLatestPrice(): BigDecimal? {
        val price = latestPrice.get() ?: return null
        val ageMs = System.currentTimeMillis() - lastPriceUpdateMs.get()
        if (ageMs > STALE_TIMEOUT_MS) {
            log.warn("[PRICE FEED] Preço CEX desatualizado há {} ms — ciclo pausado até reconexão.", ageMs)
            return null
        }
        return price
    }

    /**
     * Retorna o preço mais recente para [productId] (ex: "UNI-USD", "LINK-USD"),
     * ou null se o feed ainda não recebeu um tick para esse produto.
     */
    fun getLatestPriceFor(productId: String): BigDecimal? = prices[productId]

    // ─── Reconexão com backoff exponencial ───────────────────────────────────

    private fun scheduleReconnect() {
        if (shuttingDown) return
        // Backoff: 5 s, 10 s, 20 s, 40 s, máx 60 s
        val delayMs = minOf(5_000L shl reconnectAttempt, MAX_RECONNECT_DELAY_MS)
        reconnectAttempt++
        log.info("[PRICE FEED] Reconexão #{} agendada em {} ms.", reconnectAttempt, delayMs)
        reconnectScheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }
}
