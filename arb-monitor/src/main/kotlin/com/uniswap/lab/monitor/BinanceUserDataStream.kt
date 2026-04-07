package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexInventoryService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * WebSocket privado da Binance — User Data Stream.
 *
 * Fluxo:
 *   1. POST /api/v3/userDataStream (ou /fapi/v1/listenKey para Futures) → obtém listenKey
 *   2. Conecta wss://stream.binance.com:9443/ws/<listenKey>
 *   3. Renova o listenKey a cada 30 min via PUT /api/v3/userDataStream
 *   4. Ao receber evento "outboundAccountPosition" → dispara refreshBalances()
 *
 * Ativa apenas quando [arbitrage.exchanges.binance.enabled=true].
 *
 * Comparação com OKX: Binance não usa HMAC no handshake WS — a autenticação
 * é feita via listenKey obtido via REST autenticado.
 */
@Service
@ConditionalOnProperty("arbitrage.exchanges.binance.enabled", havingValue = "true")
class BinanceUserDataStream(
    @Value("\${arbitrage.exchanges.binance.api-key:}")
    private val apiKey: String,
    @Value("\${arbitrage.exchanges.binance.futures-enabled:false}")
    private val futuresEnabled: Boolean,
    private val cexInventory: CexInventoryService,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(BinanceUserDataStream::class.java)

    companion object {
        private const val SPOT_BASE_URL    = "https://api.binance.com"
        private const val FUTURES_BASE_URL = "https://fapi.binance.com"
        private const val SPOT_WS_URL      = "wss://stream.binance.com:9443/ws"
        private const val FUTURES_WS_URL   = "wss://fstream.binance.com/ws"

        /** Binance invalida listenKey após 60 min sem keepalive — renovamos a cada 30 min para segurança. */
        private const val LISTEN_KEY_RENEWAL_INTERVAL_MIN = 30L

        /** Reconexão com backoff: 5s, 10s, 20s, …, max 60s. */
        private const val MAX_RECONNECT_DELAY_S = 60L
    }

    private val restClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val wsClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "binance-us-stream").also { it.isDaemon = true }
    }

    @Volatile private var listenKey:        String?         = null
    @Volatile private var socket:           WebSocket?      = null
    @Volatile private var shuttingDown:     Boolean         = false
    @Volatile private var reconnectAttempt: Int             = 0

    private var renewalFuture: ScheduledFuture<*>? = null

    // ─── Lifecycle ────────────────────────────────────────────────────────────

    @PostConstruct
    fun start() {
        if (apiKey.isBlank()) {
            log.warn("[BINANCE-WS] api-key ausente. User Data Stream desativado.")
            return
        }
        log.info("[BINANCE-WS] Iniciando User Data Stream (mode: {}).", if (futuresEnabled) "FUTURES" else "SPOT")
        scheduler.execute { connectWithListenKey() }
    }

    @PreDestroy
    fun stop() {
        shuttingDown = true
        renewalFuture?.cancel(false)
        revokeListenKey()
        socket?.close(1000, "Shutdown")
        scheduler.shutdown()
        log.info("[BINANCE-WS] User Data Stream desligado.")
    }

    // ─── Core flow ───────────────────────────────────────────────────────────

    private fun connectWithListenKey() {
        val key = fetchListenKey() ?: run {
            log.error("[BINANCE-WS] Falha ao obter listenKey. Tentando novamente em 10s.")
            if (!shuttingDown) scheduler.schedule({ connectWithListenKey() }, 10, TimeUnit.SECONDS)
            return
        }
        listenKey = key
        scheduleRenewal()
        connect(key)
    }

    private fun connect(key: String) {
        if (shuttingDown) return
        val wsBase = if (futuresEnabled) FUTURES_WS_URL else SPOT_WS_URL
        val request = Request.Builder().url("$wsBase/$key").build()

        socket = wsClient.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                log.info("[BINANCE-WS] Conectado ao User Data Stream.")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[BINANCE-WS] Fechando WS [{} — {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[BINANCE-WS] Falha no stream: {}. Reconectando.", t.message)
                if (!shuttingDown) scheduleReconnect()
            }
        })
    }

    // ─── Message handling ────────────────────────────────────────────────────

    private fun handleMessage(text: String) {
        try {
            val node     = objectMapper.readTree(text)
            val eventType = node["e"]?.asText() ?: return

            when (eventType) {
                // SPOT: notifica quando saldos mudam (order fill, depósito, withdraw, etc.)
                "outboundAccountPosition" -> {
                    log.info("[BINANCE-WS] PUSH outboundAccountPosition — disparando refreshBalances()")
                    cexInventory.refreshBalances()
                }

                // Futures: notifica quando a conta de margin é atualizada
                "ACCOUNT_UPDATE" -> {
                    log.info("[BINANCE-WS] PUSH ACCOUNT_UPDATE (Futures) — disparando refreshBalances()")
                    cexInventory.refreshBalances()
                }

                // Futures: order fill confirmado
                "ORDER_TRADE_UPDATE" -> {
                    val status = node["o"]?.get("X")?.asText()
                    if (status == "FILLED" || status == "PARTIALLY_FILLED") {
                        log.info("[BINANCE-WS] ORDER_TRADE_UPDATE ({}) — disparando refreshBalances()", status)
                        cexInventory.refreshBalances()
                    }
                }
            }
        } catch (e: Exception) {
            log.debug("[BINANCE-WS] Erro ao parsear mensagem: {}", e.message)
        }
    }

    // ─── ListenKey management ─────────────────────────────────────────────────

    /**
     * Busca um novo listenKey via REST autenticado com X-MBX-APIKEY.
     * Usa endpoint SPOT ou FUTURES dependendo do modo configurado.
     */
    private fun fetchListenKey(): String? {
        val base     = if (futuresEnabled) FUTURES_BASE_URL else SPOT_BASE_URL
        val endpoint = if (futuresEnabled) "/fapi/v1/listenKey" else "/api/v3/userDataStream"
        return try {
            val request = Request.Builder()
                .url("$base$endpoint")
                .addHeader("X-MBX-APIKEY", apiKey)
                .post("".toRequestBody("application/json".toMediaType()))
                .build()

            restClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    log.error("[BINANCE-WS] Falha ao obter listenKey: HTTP {}", resp.code)
                    return null
                }
                val body = resp.body?.string() ?: return null
                objectMapper.readTree(body)["listenKey"]?.asText()
            }
        } catch (e: Exception) {
            log.error("[BINANCE-WS] Exceção ao buscar listenKey: {}", e.message)
            null
        }
    }

    /**
     * Renova o listenKey via PUT para evitar expiração (Binance expira após 60 min sem keepalive).
     */
    private fun renewListenKey() {
        val key  = listenKey ?: return
        val base = if (futuresEnabled) FUTURES_BASE_URL else SPOT_BASE_URL
        val endpoint = if (futuresEnabled) "/fapi/v1/listenKey" else "/api/v3/userDataStream"
        try {
            val request = Request.Builder()
                .url("$base$endpoint")
                .addHeader("X-MBX-APIKEY", apiKey)
                .put("".toRequestBody("application/json".toMediaType()))
                .build()
            restClient.newCall(request).execute().use { resp ->
                if (resp.isSuccessful) {
                    log.debug("[BINANCE-WS] listenKey renovado com sucesso.")
                } else {
                    log.warn("[BINANCE-WS] Falha ao renovar listenKey: HTTP {}. Cancelando renovação e reconectando.", resp.code)
                    // Cancela o renewalFuture atual antes de reconectar — connectWithListenKey()
                    // vai chamar scheduleRenewal() com o novo listenKey, evitando dois renovadores paralelos.
                    renewalFuture?.cancel(false)
                    renewalFuture = null
                    scheduleReconnect()
                }
            }
        } catch (e: Exception) {
            log.error("[BINANCE-WS] Exceção ao renovar listenKey: {}", e.message)
        }
    }

    /**
     * Revoga o listenKey ao desligar (boa prática — libera recursos no lado da Binance).
     */
    private fun revokeListenKey() {
        val key = listenKey ?: return
        val base = if (futuresEnabled) FUTURES_BASE_URL else SPOT_BASE_URL
        val endpoint = if (futuresEnabled) "/fapi/v1/listenKey" else "/api/v3/userDataStream"
        try {
            val request = Request.Builder()
                .url("$base$endpoint?listenKey=$key")
                .addHeader("X-MBX-APIKEY", apiKey)
                .delete()
                .build()
            restClient.newCall(request).execute().close()
            log.debug("[BINANCE-WS] listenKey revogado.")
        } catch (_: Exception) { /* best-effort */ }
    }

    // ─── Scheduling helpers ─────────────────────────────────────────────────

    private fun scheduleRenewal() {
        renewalFuture?.cancel(false)
        renewalFuture = scheduler.scheduleWithFixedDelay(
            { if (!shuttingDown) renewListenKey() },
            LISTEN_KEY_RENEWAL_INTERVAL_MIN,
            LISTEN_KEY_RENEWAL_INTERVAL_MIN,
            TimeUnit.MINUTES
        )
    }

    private fun scheduleReconnect() {
        if (shuttingDown) return
        val delaySec = minOf(5L shl reconnectAttempt, MAX_RECONNECT_DELAY_S)
        reconnectAttempt++
        log.info("[BINANCE-WS] Reconexão #{} em {}s.", reconnectAttempt, delaySec)
        scheduler.schedule({ connectWithListenKey() }, delaySec, TimeUnit.SECONDS)
    }
}
