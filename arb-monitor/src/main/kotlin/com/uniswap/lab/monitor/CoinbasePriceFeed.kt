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
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Opens a WebSocket connection to the Coinbase exchange feed and
 * subscribes to the ETH-USD ticker channel.
 *
 * Latest mid-price is stored in an AtomicReference so the EthArbEngine
 * can read it from any thread without blocking.
 */
@Service
class CoinbasePriceFeed : PriceFeed {

    private val log = LoggerFactory.getLogger(CoinbasePriceFeed::class.java)

    private val mapper = ObjectMapper().registerKotlinModule()

    /** Preços mais recentes indexados por product_id (ex: "ETH-USD", "UNI-USD"). */
    private val prices = ConcurrentHashMap<String, BigDecimal>()

    // Mantido para retrocompatibilidade com o EthArbEngine.evaluate()
    private val latestPrice: AtomicReference<BigDecimal?> = AtomicReference(null)

    companion object {
        private val SUBSCRIBED_PRODUCTS = listOf("ETH-USD", "UNI-USD", "LINK-USD", "ENA-USD")
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)   // keep-alive for WebSocket
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null

    @PostConstruct
    fun connect() {
        val request = Request.Builder()
            .url("wss://ws-feed.exchange.coinbase.com")
            .build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                val subscribeMsg = mapper.writeValueAsString(
                    mapOf(
                        "type" to "subscribe",
                        "channels" to listOf(
                            mapOf("name" to "ticker", "product_ids" to SUBSCRIBED_PRODUCTS)
                        )
                    )
                )
                ws.send(subscribeMsg)
                log.info("Coinbase WebSocket connected — subscribed to {}", SUBSCRIBED_PRODUCTS)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)
                    if (node["type"]?.asText() != "ticker") return
                    val productId = node["product_id"]?.asText() ?: return
                    node["price"]?.asText()?.let { raw ->
                        val price = BigDecimal(raw)
                        prices[productId] = price
                        // retrocompatibilidade: replica ETH-USD na referência legada
                        if (productId == "ETH-USD") latestPrice.set(price)
                    }
                } catch (ex: Exception) {
                    log.debug("Skipping unparseable frame: {}", ex.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("Coinbase WebSocket closing [{} {}]", code, reason)
                ws.close(1000, null)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("Coinbase WebSocket failure: {}", t.message)
            }
        })
    }

    @PreDestroy
    fun disconnect() {
        socket?.close(1000, "Application shutdown")
        client.dispatcher.executorService.shutdown()
    }

    /** Returns the most recent ETH-USD price, or null if feed not yet initialised. */
    override fun getLatestPrice(): BigDecimal? = latestPrice.get()

    /**
     * Returns the most recent price for [productId] (ex: "UNI-USD", "LINK-USD"),
     * or null if the feed has not yet received a tick for that product.
     */
    fun getLatestPriceFor(productId: String): BigDecimal? = prices[productId]
}
