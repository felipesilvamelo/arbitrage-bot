package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.web3j.abi.EventEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Event
import org.web3j.abi.datatypes.generated.Uint256
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Escuta eventos ERC-20 Transfer da blockchain via eth_subscribe("logs") sobre WebSocket
 * e invalida o cache do WalletManager a cada movimentação financeira detectada.
 *
 * Substitui a implementação anterior baseada em web3j.ethLogFlowable (HTTP polling),
 * que criava filtros server-side sujeitos à expiração pelo provedor (~5 min),
 * gerando WARNs repetidos de "filter not found" e reconexões em loop.
 *
 * Com WebSocket e eth_subscribe, a assinatura é mantida pelo provedor enquanto
 * a conexão estiver ativa — sem filtros server-side expiráveis.
 *
 * A URL WebSocket é derivada automaticamente de [rpcUrl]:
 *   https:// → wss://    http:// → ws://
 */
@Service
class WalletStateFeed(
    private val walletManager: WalletManager,
    private val pairConfig:    PairConfigProvider,
    @Value("\${blockchain.rpc-url:}")
    private val rpcUrl: String,
    @Value("\${arbitrage.network.ws.enabled:true}")
    private val wssEnabled: Boolean,
) {
    private val log    = LoggerFactory.getLogger(WalletStateFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    companion object {
        val TRANSFER_EVENT = Event(
            "Transfer",
            listOf(
                object : TypeReference<Address>(true) {}, // indexed from
                object : TypeReference<Address>(true) {}, // indexed to
                object : TypeReference<Uint256>(false) {} // value
            )
        )
        val TRANSFER_EVENT_HASH: String = EventEncoder.encode(TRANSFER_EVENT)
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var shuttingDown = false

    private val reconnectAttempt = AtomicInteger(0)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wallet-state-feed-reconnect").also { it.isDaemon = true }
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        // 45s: evita timeout de pong observado na Chainstack (~35s) que gerava
        // ciclos "connect → ping sem pong → reconnect" a cada ~90s, cada um
        // disparando novo eth_subscribe e consumindo RU desnecessariamente.
        .pingInterval(45, TimeUnit.SECONDS)
        .build()

    @PostConstruct
    fun start() {
        if (!wssEnabled) {
            log.warn("[WALLET-FEED] WSS desativado via propriedades. Carteira operará com Time-To-Live restrito (90s).")
            return
        }
        if (rpcUrl.isBlank()) {
            log.warn("[WALLET-FEED] blockchain.rpc-url não configurado — feed de carteira desativado.")
            return
        }
        connect()
    }

    private fun connect() {
        if (shuttingDown) return

        val tokensToWatch = buildTokenList()
        val paddedWallet  = "0x000000000000000000000000" +
            walletManager.walletAddress.removePrefix("0x").lowercase()

        val wssUrl = rpcUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://",  "ws://")

        log.info(
            "[WALLET-FEED] Conectando ao WebSocket: {} | tokens={} | wallet={}",
            wssUrl, tokensToWatch.size, walletManager.walletAddress,
        )

        val request = Request.Builder().url(wssUrl).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt.set(0)
                val (outboundMsg, inboundMsg) = buildSubscribeMessages(paddedWallet, tokensToWatch)
                ws.send(outboundMsg)
                ws.send(inboundMsg)
                log.info(
                    "[WALLET-FEED] Conectado — Transfer escopado à wallet={} em {} token(s).",
                    walletManager.walletAddress, tokensToWatch.size,
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleFrame(text, paddedWallet)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log.warn("[WALLET-FEED] WebSocket fechando [{} {}]", code, reason)
                ws.close(1000, null)
                if (!shuttingDown && code != 1000) scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                log.error("[WALLET-FEED] Falha no WebSocket: {} — reconectando.", t.message)
                if (!shuttingDown) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (shuttingDown) return
        val attempt  = reconnectAttempt.getAndIncrement()
        val delayMs  = minOf(5_000L shl attempt, 60_000L)
        log.info("[WALLET-FEED] Reconexão #{} em {} ms.", attempt + 1, delayMs)
        scheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun buildTokenList(): Set<String> {
        val tokens = mutableSetOf(
            "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913" // USDC Base
        )
        pairConfig.activePairs().forEach {
            tokens.add(it.baseToken.address.lowercase())
            tokens.add(it.quoteToken.address.lowercase())
        }
        return tokens
    }

    /**
     * Constrói o par de mensagens JSON-RPC (outbound/inbound) para escopar o
     * \`eth_subscribe\` à wallet. Duas subscrições são necessárias porque o
     * eth_subscribe não suporta filtro OR em topics. Visível para testes.
     */
    internal fun buildSubscribeMessages(
        paddedWallet: String,
        tokensToWatch: Set<String>,
    ): Pair<String, String> {
        val outboundMsg = mapper.writeValueAsString(mapOf(
            "id"      to 1,
            "jsonrpc" to "2.0",
            "method"  to "eth_subscribe",
            "params"  to listOf(
                "logs",
                mapOf(
                    "address" to tokensToWatch.toList(),
                    "topics"  to listOf<Any?>(TRANSFER_EVENT_HASH, paddedWallet, null),
                )
            )
        ))
        val inboundMsg = mapper.writeValueAsString(mapOf(
            "id"      to 2,
            "jsonrpc" to "2.0",
            "method"  to "eth_subscribe",
            "params"  to listOf(
                "logs",
                mapOf(
                    "address" to tokensToWatch.toList(),
                    "topics"  to listOf<Any?>(TRANSFER_EVENT_HASH, null, paddedWallet),
                )
            )
        ))
        return outboundMsg to inboundMsg
    }

    /**
     * Processa um frame JSON-RPC recebido do WebSocket, invalidando o cache ERC-20
     * apenas quando a Transfer envolve o [paddedWallet]. Visível para testes.
     * Preserva o guard client-side como defesa em profundidade contra
     * reconfiguração futura do filtro server-side.
     */
    internal fun handleFrame(text: String, paddedWallet: String) {
        try {
            val node = mapper.readTree(text)

            // Confirmação das subscrições escopadas (id=1 outbound, id=2 inbound).
            val msgId = node["id"]?.asInt()
            if ((msgId == 1 || msgId == 2) && node["result"] != null) {
                log.info(
                    "[WALLET-FEED] Assinado com sucesso (id={}, subscriptionId={}).",
                    msgId, node["result"].asText(),
                )
                return
            }

            // Notificação de log (eth_subscription)
            val result = node["params"]?.get("result") ?: return
            val topics = result["topics"] ?: return
            if (topics.size() < 3) return

            val from = topics[1].asText().lowercase()
            val to   = topics[2].asText().lowercase()

            if (from == paddedWallet || to == paddedWallet) {
                val tokenAddr = result["address"]?.asText()?.lowercase() ?: return
                log.info(
                    "[WALLET-FEED] Transfer detectado → invalidando cache ERC-20: {}",
                    tokenAddr,
                )
                walletManager.invalidateErc20BalanceCache(tokenAddr, walletManager.walletAddress)
            }
        } catch (ex: Exception) {
            log.debug("[WALLET-FEED] Frame ignorado: {}", ex.message)
        }
    }

    @PreDestroy
    fun stop() {
        shuttingDown = true
        socket?.close(1000, "Application shutdown")
        scheduler.shutdown()
        client.dispatcher.executorService.shutdown()
        log.info("[WALLET-FEED] Listener desligado.")
    }
}
