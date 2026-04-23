package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.core.execution.TransactionFactory
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Feed de preço DEX via eth_subscribe("logs") sobre WebSocket RPC (Chainstack / QuickNode).
 *
 * Assina o evento Swap do PoolManager V4 para todos os pares registrados via [registerPairs].
 * A cada swap on-chain, decodifica sqrtPriceX96 do calldata do log e converte para preço
 * humano usando a configuração do [PairConfig] (decimalAdjustment, baseIsToken0).
 *
 * A URL WebSocket é derivada automaticamente de [rpcUrl] (BASE_RPC_URL):
 *   https:// → wss://    http:// → ws://
 * Chainstack e QuickNode expõem o mesmo path para HTTP e WSS; o token de autenticação
 * presente na URL Chainstack (ex: /TOKEN) é preservado automaticamente pelo replace.
 *
 * - Preço por par armazenado em [ConcurrentHashMap] — zero eth_call no hot-path
 * - Guard de stale: [isStaleFor] detecta feed inativo por par (padrão 30 s)
 * - Reconexão automática com backoff exponencial (5 s → 60 s)
 * - Desativado graciosamente se [rpcUrl] estiver em branco
 */
@Component
class UniswapDexPriceFeed(
    @Value("\${blockchain.rpc-url:}")
    private val rpcUrl: String,
    @Value("\${blockchain.pool-manager-address:0x498581ff718922c3f8e6a244956af099b2652b2b}")
    private val poolManagerAddress: String,
    private val txFactory: TransactionFactory,
) {
    private val log    = LoggerFactory.getLogger(UniswapDexPriceFeed::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    // ── Estado por pool ───────────────────────────────────────────────────────
    private val prices          = ConcurrentHashMap<String, BigDecimal>() // poolIdHex → preço
    private val sqrtPrices      = ConcurrentHashMap<String, BigInteger>() // poolIdHex → sqrtPriceX96 raw
    private val lastUpdateMs    = ConcurrentHashMap<String, Long>()       // poolIdHex → timestamp
    private val poolIdToPair    = ConcurrentHashMap<String, PairConfig>() // poolIdHex → par
    private val pairIdToPoolId  = ConcurrentHashMap<String, String>()     // pair.id   → poolIdHex

    @Volatile private var reconnectAttempt = 0
    @Volatile private var shuttingDown     = false
    @Volatile private var socket: WebSocket? = null

    private val reconnectScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dex-ws-reconnect").also { it.isDaemon = true }
        }

    companion object {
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

        private val TWO_POW_96 = BigDecimal("79228162514264337593543950336")

        // 5 minutos: quando Alchemy retorna 429, backoff agressivo reduz pressão
        // e evita que tentativas frequentes agravem o rate-limit.
        private const val MAX_RECONNECT_DELAY_MS = 300_000L
        const val STALE_TIMEOUT_MS               = 30_000L

        /**
         * Teto absoluto de preço DEX aceito pelo feed.
         * Qualquer ativo do portfólio que ultrapasse $1 000 000 por unidade indica
         * sqrtPriceX96 corrompido (pool vazia, pool ID errado ou overflow de tick).
         */
        val MAX_PRICE_CEILING: BigDecimal = BigDecimal("1000000")
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)  // 10s: previne encerramento silencioso pelo proxy reverso da Chainstack
        .build()

    fun connect() {
        if (shuttingDown) return
        if (rpcUrl.isBlank()) {
            log.warn("[DEX-FEED] blockchain.rpc-url não configurado — feed DEX via WebSocket desativado.")
            return
        }

        val allPoolIds = poolIdToPair.keys.toList()
        if (allPoolIds.isEmpty()) {
            log.warn("[DEX-FEED] Nenhum par registrado — assinatura WebSocket adiada até registerPairs().")
            return
        }

        // Deriva URL WebSocket do RPC HTTP: https:// → wss://, http:// → ws://
        val wssUrl = rpcUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://",  "ws://")

        val swapTopic = "0x" + Hash.sha3(SWAP_EVENT_SIG.toByteArray())
            .joinToString("") { "%02x".format(it) }

        log.info("[DEX-FEED] Conectando ao WebSocket: {}", wssUrl)
        log.info("[DEX-FEED] PoolManager={} | pools={}", poolManagerAddress, allPoolIds)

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
                            // Array de pool IDs → Alchemy/QuickNode aplica filtro OR em topics[1]
                            "topics"  to listOf(swapTopic, allPoolIds),
                        )
                    )
                ))
                ws.send(msg)
                log.info("[DEX-FEED] Conectado — assinando {} pool(s): {}", allPoolIds.size, allPoolIds)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val node = mapper.readTree(text)

                    // Resposta ao eth_subscribe (id=1) — confirma subscrição
                    if (node["id"]?.asInt() == 1 && node["result"] != null) {
                        log.info("[DEX-FEED] Assinado {} pool(s) (subscriptionId={})",
                            allPoolIds.size, node["result"].asText())
                        return
                    }

                    // Notificação de log (eth_subscription)
                    val result = node["params"]?.get("result") ?: return
                    val data   = result["data"]?.asText() ?: return
                    val hex    = data.removePrefix("0x")

                    // Dados mínimos: 3 slots de 32 bytes (amount0 + amount1 + sqrtPriceX96)
                    if (hex.length < (SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT) * 2) return

                    val bytes        = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    val sqrtPriceX96 = BigInteger(
                        1, bytes.copyOfRange(SQRT_PRICE_OFFSET, SQRT_PRICE_OFFSET + SQRT_PRICE_SLOT)
                    )
                    if (sqrtPriceX96 == BigInteger.ZERO) return

                    val sqrtRatio = BigDecimal(sqrtPriceX96)
                        .divide(TWO_POW_96, 30, RoundingMode.HALF_UP)

                    val incomingPoolId = result["topics"]?.get(1)?.asText() ?: return
                    val pair           = poolIdToPair[incomingPoolId] ?: return

                    val priceRaw = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
                    val price    = if (pair.baseIsToken0)
                        priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
                    else
                        pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)

                    // ── Sanidade do preço DEX ─────────────────────────────────────────────
                    // sqrtPriceX96 próximo a 2^160 (pool sem liquidez ou pool ID errado)
                    // gera priceRaw ≈ 2^128 que ultrapassa NUMERIC(18,8) do banco.
                    // Teto absoluto: nenhum ativo do portfólio vale mais de $1 000 000/unidade.
                    if (price <= BigDecimal.ZERO || price > MAX_PRICE_CEILING) {
                        log.warn("[DEX-FEED][{}] Preço DEX rejeitado (teto absoluto): {} (sqrtPriceX96={}) — evento descartado.",
                            pair.id, price.toPlainString(), sqrtPriceX96)
                        return
                    }
                    // Teto relativo: variação >10× em relação ao último preço conhecido é corrupção.
                    val lastKnown = prices[incomingPoolId]
                    if (lastKnown != null && lastKnown > BigDecimal.ZERO) {
                        val ratio = if (price > lastKnown) price.divide(lastKnown, 4, RoundingMode.HALF_UP)
                                    else lastKnown.divide(price, 4, RoundingMode.HALF_UP)
                        if (ratio > BigDecimal.TEN) {
                            log.warn("[DEX-FEED][{}] Preço DEX rejeitado (desvio {}x): {} → {} (sqrtPriceX96={}) — evento descartado.",
                                pair.id, ratio.setScale(2, RoundingMode.HALF_UP),
                                lastKnown.toPlainString(), price.toPlainString(), sqrtPriceX96)
                            return
                        }
                    }

                    log.debug("[DEX-FEED][{}] Swap: sqrtPriceX96={} → preço={}", pair.id, sqrtPriceX96, price)
                    prices[incomingPoolId]       = price
                    sqrtPrices[incomingPoolId]   = sqrtPriceX96
                    lastUpdateMs[incomingPoolId] = System.currentTimeMillis()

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

    // ─── API pública ───────────────────────────────────────────────────────────

    /**
     * Registra pares e (re)conecta o WebSocket incluindo os novos pool IDs na assinatura.
     *
     * Deve ser chamado por [com.uniswap.lab.app.config.PairEngineConfig] com todos os pares
     * ativos (incluindo ETH/USDC). Substitui qualquer registro anterior com a nova lista.
     *
     * Apenas pares [DexProtocol.UNISWAP_V4] são subscritos — pares V3 emitem Swap na
     * própria pool, não no PoolManager, portanto não geram eventos úteis aqui e manter
     * a assinatura só queima RU do plano Chainstack.
     */
    fun registerPairs(pairs: List<PairConfig>) {
        val v4Pairs = pairs.filter { it.dexProtocol == DexProtocol.UNISWAP_V4 }
        v4Pairs.forEach { pair ->
            val c0 = if (pair.baseIsToken0) pair.baseToken.address else pair.quoteToken.address
            val c1 = if (pair.baseIsToken0) pair.quoteToken.address else pair.baseToken.address
            val poolIdBytes = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
            val poolIdHex   = "0x" + poolIdBytes.joinToString("") { "%02x".format(it) }
            poolIdToPair[poolIdHex]  = pair
            pairIdToPoolId[pair.id]  = poolIdHex
            log.info("[DEX-FEED] Par registrado: {} → poolId={}", pair.id, poolIdHex)
        }

        if (v4Pairs.isEmpty()) {
            val skipped = pairs.size
            log.info(
                "[DEX-FEED] Nenhum par V4 na lista ({} par(es) V3 ignorados) — WebSocket permanece desconectado.",
                skipped,
            )
            // Se o feed já estava conectado a uma lista V4 prévia que agora foi substituída
            // por uma lista sem V4, fechamos o socket para liberar o slot WS.
            socket?.close(1000, "Nenhum par V4 restante após registerPairs")
            socket = null
            return
        }

        reconnect()
    }

    /**
     * Preço mais recente do par capturado via Swap on-chain (WebSocket cache).
     * Retorna null se nenhum swap foi recebido ainda (pool de baixa atividade).
     * Nesse caso, o caller deve fazer fallback para [com.uniswap.lab.core.execution.ExecutionService.fetchDexPrice].
     */
    fun latestPriceFor(pair: PairConfig): BigDecimal? {
        val poolIdHex = pairIdToPoolId[pair.id] ?: return null
        if (isStaleFor(pair)) return null
        return prices[poolIdHex]?.takeIf { it > BigDecimal.ZERO }
    }

    /**
     * sqrtPriceX96 raw (uint160) do último Swap on-chain recebido via WebSocket para [pair].
     * Retorna null se nenhum swap foi recebido ainda ou se o feed está stale.
     *
     * Pode ser passado diretamente para [com.uniswap.lab.core.execution.ExecutionService.executePairTrade]
     * via [preloadedSqrtPrice] para evitar um segundo eth_call de getSlot0 por trade.
     */
    fun latestSqrtPriceFor(pair: PairConfig): BigInteger? {
        val poolIdHex = pairIdToPoolId[pair.id] ?: return null
        if (isStaleFor(pair)) return null
        return sqrtPrices[poolIdHex]?.takeIf { it > BigInteger.ZERO }
    }

    /** Identificadores de pares atualmente subscritos (apenas V4). Visível para testes. */
    internal fun registeredPairIds(): Set<String> = pairIdToPoolId.keys.toSet()

    /** true se o feed mantém socket WebSocket ativo no momento. Visível para testes. */
    internal fun isSocketConnected(): Boolean = socket != null

    /**
     * true se o feed do par está stale (sem swap há mais de [maxAgeMs] ms ou nunca recebido).
     */
    fun isStaleFor(pair: PairConfig, maxAgeMs: Long = STALE_TIMEOUT_MS): Boolean {
        val poolIdHex = pairIdToPoolId[pair.id] ?: return true
        val last      = lastUpdateMs[poolIdHex] ?: return true
        return System.currentTimeMillis() - last > maxAgeMs
    }

    /** Fecha o socket atual e reabre com a lista de pool IDs atualizada. */
    private fun reconnect() {
        if (shuttingDown) return
        socket?.close(1000, "Reconnecting with updated pool list")
        socket = null
        connect()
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
