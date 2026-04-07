package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexInventoryService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import okhttp3.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * WebSocket privado da OKX.
 * Conecta em wss://ws.okx.com:8443/ws/v5/private
 * Efetua login via HMAC e assina o canal "account".
 * Substitui o polling REST do CexInventoryService por notificação push.
 *
 * Ativa apenas quando [arbitrage.exchanges.okx.enabled=true] (padrão: true).
 */
@Service
@ConditionalOnProperty("arbitrage.exchanges.okx.enabled", havingValue = "true", matchIfMissing = true)
class OkxUserDataStream(
    @Value("\${okx.api-key:}")
    private val apiKey: String,
    @Value("\${okx.secret-key:}")
    private val secretKey: String,
    @Value("\${okx.passphrase:}")
    private val passphrase: String,
    private val cexInventory: CexInventoryService,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(OkxUserDataStream::class.java)

    companion object {
        private const val WS_URL = "wss://ws.okx.com:8443/ws/v5/private"

        /** Intervalo fixo de ping para manter a conexão viva (OKX fecha após 30s sem atividade). */
        private const val PING_INTERVAL_S = 25L

        /** Backoff exponencial: 5s, 10s, 20s, 40s, máx 60s. */
        private const val MAX_RECONNECT_DELAY_S = 60L
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket:       WebSocket? = null
    @Volatile private var shuttingDown: Boolean    = false

    /** Controla o task de ping — cancelado e recriado a cada reconexão para evitar acúmulo. */
    @Volatile private var pingFuture: ScheduledFuture<*>? = null

    private val reconnectAttempt = AtomicInteger(0)

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "okx-private-ws").also { it.isDaemon = true }
    }

    @PostConstruct
    fun connect() {
        if (apiKey.isBlank() || secretKey.isBlank()) {
            log.warn("[OKX-WS-PRIVATE] Credenciais ausentes. Stream privado desativado.")
            return
        }
        log.info("[OKX-WS-PRIVATE] Iniciando User Data Stream.")
        scheduler.execute { openSocket() }
    }

    @PreDestroy
    fun disconnect() {
        shuttingDown = true
        pingFuture?.cancel(false)
        socket?.close(1000, "Shutdown")
        scheduler.shutdown()
        log.info("[OKX-WS-PRIVATE] User Data Stream desligado.")
    }

    // ─── Core flow ────────────────────────────────────────────────────────────

    private fun openSocket() {
        if (shuttingDown) return
        val request = Request.Builder().url(WS_URL).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt.set(0)
                log.info("[OKX-WS-PRIVATE] Conexão aberta. Solicitando Login...")
                login(ws)

                // Cancela ping anterior (de reconexões anteriores) antes de criar novo.
                pingFuture?.cancel(false)
                pingFuture = scheduler.scheduleWithFixedDelay(
                    { if (!shuttingDown) ws.send("ping") },
                    PING_INTERVAL_S, PING_INTERVAL_S, TimeUnit.SECONDS
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "pong") return
                try {
                    val node = objectMapper.readTree(text)
                    when {
                        node["event"]?.asText() == "login" -> {
                            val code = node["code"]?.asText()
                            if (code == "0") {
                                log.info("[OKX-WS-PRIVATE] Login aceito. Assinando canal 'account'.")
                                ws.send("""{"op": "subscribe", "args": [{"channel": "account"}]}""")
                            } else {
                                log.error("[OKX-WS-PRIVATE] Falha no login: {}", node["msg"]?.asText())
                            }
                        }
                        node["arg"]?.get("channel")?.asText() == "account" -> {
                            node["data"]?.firstOrNull() ?: return
                            log.info("[OKX-WS-PRIVATE] PUSH recebido (Account Update) — disparando refreshBalances().")
                            cexInventory.refreshBalances()
                        }
                    }
                } catch (e: Exception) {
                    log.debug("[OKX-WS-PRIVATE] Erro no parsing de stream: {}", e.message)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[OKX-WS-PRIVATE] Fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[OKX-WS-PRIVATE] Falha: {}. Reconectando em breve.", t.message)
                if (!shuttingDown) scheduleReconnect()
            }
        })
    }

    // ─── Autenticação ─────────────────────────────────────────────────────────

    private fun login(ws: WebSocket) {
        val timestamp = Instant.now().epochSecond.toString()
        val prehash   = timestamp + "GET" + "/users/self/verify"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey.toByteArray(), "HmacSHA256"))
        val sign = Base64.getEncoder().encodeToString(mac.doFinal(prehash.toByteArray()))

        val loginMsg = """{"op":"login","args":[{"apiKey":"$apiKey","passphrase":"$passphrase","timestamp":"$timestamp","sign":"$sign"}]}"""
        ws.send(loginMsg)
    }

    // ─── Scheduling helpers ───────────────────────────────────────────────────

    private fun scheduleReconnect() {
        if (shuttingDown) return
        val attempt  = reconnectAttempt.getAndIncrement()
        val delaySec = minOf(5L shl attempt, MAX_RECONNECT_DELAY_S)
        log.info("[OKX-WS-PRIVATE] Reconexão #{} em {}s.", attempt + 1, delaySec)
        scheduler.schedule({ openSocket() }, delaySec, TimeUnit.SECONDS)
    }
}
