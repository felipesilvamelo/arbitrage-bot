package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.cex.CexInventoryService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import okhttp3.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * WebSocket privado da OKX.
 * Conecta em wss://ws.okx.com:8443/ws/v5/private
 * Efetua login via HMAC e assina o canal "account".
 * Subverte a necessidade de Polling do CexInventoryService.
 */
@Service
class OkxUserDataStream(
    @Value("\${arbitrage.cex.okx.api-key:}")
    private val apiKey: String,
    @Value("\${arbitrage.cex.okx.secret-key:}")
    private val secretKey: String,
    @Value("\${arbitrage.cex.okx.passphrase:}")
    private val passphrase: String,
    private val cexInventory: CexInventoryService,
) {
    private val log = LoggerFactory.getLogger(OkxUserDataStream::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var shuttingDown = false

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "okx-private-ws").also { it.isDaemon = true }
    }

    @PostConstruct
    fun connect() {
        if (apiKey.isBlank() || secretKey.isBlank()) {
            log.warn("[OKX-WS-PRIVATE] Credenciais ausentes. Stream privado desativado.")
            return
        }

        val request = Request.Builder().url("wss://ws.okx.com:8443/ws/v5/private").build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                log.info("[OKX-WS-PRIVATE] Conexão aberta. Solicitando Login...")
                login(ws)
                scheduler.scheduleWithFixedDelay(
                    { if (!shuttingDown) ws.send("ping") },
                    25L, 25L, TimeUnit.SECONDS
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "pong") return
                try {
                    val node = mapper.readTree(text)
                    if (node["event"]?.asText() == "login") {
                        val code = node["code"]?.asText()
                        if (code == "0") {
                            log.info("[OKX-WS-PRIVATE] Login aceito. Assinando canal 'account'.")
                            val subMsg = """{"op": "subscribe", "args": [{"channel": "account"}]}"""
                            ws.send(subMsg)
                        } else {
                            log.error("[OKX-WS-PRIVATE] Falha no login: {}", node["msg"]?.asText())
                        }
                        return
                    }

                    if (node["arg"]?.get("channel")?.asText() == "account") {
                        val dataNode = node["data"]?.firstOrNull() ?: return
                        log.info("[OKX-WS-PRIVATE] PUSH Recebido (Account Update) — Disparando Refresh no CEX Inventory.")
                        // Ao receber alteração de saldo, puxamos imediatamente forçando a consistência CEX
                        cexInventory.refreshBalances()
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

    private fun login(ws: WebSocket) {
        val timestamp = (Instant.now().epochSecond + 1).toString()
        val prehash = timestamp + "GET" + "/users/self/verify"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey.toByteArray(), "HmacSHA256"))
        val sign = Base64.getEncoder().encodeToString(mac.doFinal(prehash.toByteArray()))

        val loginMsg = """
            {
                "op": "login",
                "args": [{
                    "apiKey": "$apiKey",
                    "passphrase": "$passphrase",
                    "timestamp": "$timestamp",
                    "sign": "$sign"
                }]
            }
        """.trimIndent()

        ws.send(loginMsg)
    }

    private fun scheduleReconnect() {
        if (shuttingDown) return
        scheduler.schedule({ connect() }, 10, TimeUnit.SECONDS)
    }

    @PreDestroy
    fun disconnect() {
        shuttingDown = true
        scheduler.shutdown()
        socket?.close(1000, "Shutdown")
    }
}
