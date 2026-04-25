package com.uniswap.lab.cex

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.domain.models.CexTradeType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * REST client para a Binance API v3 (SPOT).
 *
 * Autenticação: HMAC-SHA256 com header X-MBX-APIKEY + query param "signature".
 * Pré-imagem: query string completa (inclusive timestamp).
 *
 * Usado como CEX alternativa para pares com [PairConfig.cexSecondaryExchange] = "BINANCE".
 * Exemplo: UNI/USDC → UNIUSDT na Binance (book mais profundo que OKX).
 */
class BinanceTradeClient @JvmOverloads constructor(
    private val apiKey:    String,
    private val secretKey: String,
    private val objectMapper: ObjectMapper,
    private val spotBaseUrl:    String = "https://api.binance.com",
    private val futuresBaseUrl: String = "https://fapi.binance.com",
) : CexTradeClient {

    /** Alias interno para preservar semântica original do código. */
    private val BASE_URL get() = spotBaseUrl
    private val FUTURES_BASE_URL get() = futuresBaseUrl

    override fun exchangeId(): String = "BINANCE"

    private val log = LoggerFactory.getLogger(BinanceTradeClient::class.java)

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val TERMINAL_STATUSES = setOf("FILLED", "CANCELED", "REJECTED", "EXPIRED")

        /**
         * TTL de resync do clock. WSL2 pode derivar ~1s em poucos minutos após suspend/wake,
         * e TTL longo amplia a janela para cair no -1021 ("Timestamp ahead of server time").
         */
        private const val TIME_SYNC_TTL_MS = 60_000L

        /** recvWindow (ms) enviado em toda requisição assinada — colchão sobre o offset. */
        private const val RECV_WINDOW_MS = 5_000L
    }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    /**
     * Delta entre o clock local e os servidores da Binance, em ms.
     *
     * SPOT (`api.binance.com`) e FUTURES (`fapi.binance.com`) rodam em clusters distintos
     * com clocks independentes — diferenças de 500–1500ms são comuns. Mantemos um offset
     * por cluster para evitar -1021 em endpoints `/fapi/...` quando o sync foi feito contra SPOT.
     *
     * Resync controlado por [TIME_SYNC_TTL_MS] para limitar o drift acumulado.
     */
    @Volatile private var spotOffsetMs: Long = 0L
    @Volatile private var spotLastSyncMs: Long = 0L
    @Volatile private var futuresOffsetMs: Long = 0L
    @Volatile private var futuresLastSyncMs: Long = 0L

    /**
     * Sincroniza o offset de tempo com o servidor da Binance do cluster indicado.
     *
     * Usa medição NTP-style: considera o RTT para estimar o instante local simétrico
     * em que o servidor mediu o tempo, evitando atribuir o RTT inteiro ao offset.
     *
     * Idempotente — re-sincroniza apenas se o TTL expirou.
     *
     * @param futures true para consultar `/fapi/v1/time`; false para `/api/v3/time` (SPOT).
     */
    fun syncServerTime(futures: Boolean = false) {
        val now = System.currentTimeMillis()
        val lastSync = if (futures) futuresLastSyncMs else spotLastSyncMs
        if (now - lastSync < TIME_SYNC_TTL_MS) return
        val url = if (futures) "$FUTURES_BASE_URL/fapi/v1/time" else "$BASE_URL/api/v3/time"
        try {
            val t0 = System.currentTimeMillis()
            val response = execute(Request.Builder().url(url).get().build())
            val t1 = System.currentTimeMillis()
            val serverTime = objectMapper.readTree(response).get("serverTime")?.asLong() ?: return
            val rtt = t1 - t0
            val localMid = t0 + rtt / 2
            val offset = serverTime - localMid
            if (futures) {
                futuresOffsetMs = offset
                futuresLastSyncMs = t1
            } else {
                spotOffsetMs = offset
                spotLastSyncMs = t1
            }
            log.info(
                "[CEX-BINANCE] Clock {} sincronizado — offset={}ms rtt={}ms",
                if (futures) "FUTURES" else "SPOT", offset, rtt,
            )
        } catch (e: Exception) {
            log.warn(
                "[CEX-BINANCE] Falha ao sincronizar clock {} com Binance: {}",
                if (futures) "FUTURES" else "SPOT", e.message,
            )
        }
    }

    /** Retorna o timestamp corrigido pelo offset do cluster (SPOT ou FUTURES). */
    private fun correctedTimestamp(futures: Boolean = false): String =
        (System.currentTimeMillis() + if (futures) futuresOffsetMs else spotOffsetMs).toString()

    // ─── Public API ───────────────────────────────────────────────────────────

    /** Cache da taxa taker da conta (fetched uma vez, TTL 1h). */
    @Volatile private var cachedTakerRate: BigDecimal? = null
    @Volatile private var takerRateFetchedAtMs: Long = 0L

    /** Símbolos registrados como Futures — usado para rotear depth/ticker para /fapi/. */
    private val futuresSymbols = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun placeMarketOrder(
        productId:     String,
        side:          String,
        baseSize:      BigDecimal?,
        quoteSize:     BigDecimal?,
        clientOrderId: String,
        tradeType:     CexTradeType,
        reduceOnly:    Boolean,
        priceLimit:    BigDecimal?,
    ): CexOrderResult {
        val sideUpper = side.uppercase()
        // Se priceLimit fornecido, usa LIMIT + IOC para slippage protection.
        val orderType = if (priceLimit != null) "LIMIT" else "MARKET"

        if (tradeType == CexTradeType.PERP) {
            val quantity = (baseSize ?: throw IllegalArgumentException(
                "baseSize required for Binance Futures PERP order"
            )).stripTrailingZeros().toPlainString()
            val params = mutableMapOf(
                "symbol"           to productId,
                "side"             to sideUpper,
                "type"             to orderType,
                "quantity"         to quantity,
                "newClientOrderId" to clientOrderId.take(36),
            )
            // Hedge mode (dualSidePosition=true) exige positionSide alinhado com a POSIÇÃO:
            //   Abrir LONG:   side=BUY,  positionSide=LONG
            //   Fechar LONG:  side=SELL, positionSide=LONG   (reduceOnly=true)
            //   Abrir SHORT:  side=SELL, positionSide=SHORT
            //   Fechar SHORT: side=BUY,  positionSide=SHORT  (reduceOnly=true)
            params["positionSide"] = if (reduceOnly) {
                // Fechando: SELL fecha LONG, BUY fecha SHORT
                if (sideUpper == "SELL") "LONG" else "SHORT"
            } else {
                // Abrindo: BUY abre LONG, SELL abre SHORT
                if (sideUpper == "BUY") "LONG" else "SHORT"
            }
            if (reduceOnly) {
                params["reduceOnly"] = "true"
            }
            if (priceLimit != null) {
                params["price"]       = priceLimit.setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                params["timeInForce"] = "IOC"
            }
            val response = signedPost("/fapi/v1/order", params, baseUrl = FUTURES_BASE_URL)
            val root = objectMapper.readValue(response, BinanceOrderResponse::class.java)
            val orderId = root.orderId?.toString()
                ?: throw RuntimeException("Binance Futures order response missing orderId")
            return if (root.status in TERMINAL_STATUSES) parseOrderResponse(root, isFutures = true)
            else pollOrderFill(orderId, productId, maxAttempts = 10, delayMs = 500, baseUrl = FUTURES_BASE_URL)
        }

        // SPOT
        val params = mutableMapOf<String, String>(
            "symbol"           to productId,
            "side"             to sideUpper,
            "type"             to orderType,
            "newClientOrderId" to clientOrderId.take(36),
        )
        if (priceLimit != null) {
            params["price"]       = priceLimit.setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            params["timeInForce"] = "IOC"
        }
        when (sideUpper) {
            "SELL" -> params["quantity"] = (baseSize
                ?: throw IllegalArgumentException("baseSize required for SELL"))
                .stripTrailingZeros().toPlainString()
            "BUY"  -> {
                if (priceLimit != null) {
                    // LIMIT orders require quantity, not quoteOrderQty
                    val price = priceLimit
                    val qty = (quoteSize ?: throw IllegalArgumentException("quoteSize required for BUY"))
                        .divide(price, 8, RoundingMode.DOWN)
                    params["quantity"] = qty.stripTrailingZeros().toPlainString()
                } else {
                    params["quoteOrderQty"] = (quoteSize
                        ?: throw IllegalArgumentException("quoteSize required for BUY"))
                        .setScale(2, RoundingMode.DOWN).toPlainString()
                }
            }
            else   -> throw IllegalArgumentException("side must be BUY or SELL, got: $side")
        }

        val response = signedPost("/api/v3/order", params)
        val root = objectMapper.readValue(response, BinanceOrderResponse::class.java)
        val orderId = root.orderId?.toString()
            ?: throw RuntimeException("Binance order response missing orderId")

        return if (root.status in TERMINAL_STATUSES) {
            parseOrderResponse(root)
        } else {
            pollOrderFill(orderId, productId, maxAttempts = 10, delayMs = 500)
        }
    }

    override fun getAccountBalance(currency: String): BigDecimal {
        val response = signedGet("/api/v3/account", emptyMap())
        val root = objectMapper.readValue(response, BinanceAccountResponse::class.java)
        return root.balances
            ?.firstOrNull { it.asset.equals(currency, ignoreCase = true) }
            ?.free?.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    /**
     * Lê snapshot agregado de equity, margem e PnL não realizado via `/fapi/v2/account`.
     *
     * Binance USD-M Futures retorna:
     *  - `totalMarginBalance` = wallet + unrealizedPnl → usamos como equity total.
     *  - `totalMaintMargin`   = margem de manutenção exigida.
     *  - `totalUnrealizedProfit` = PnL não realizado.
     *
     * marginRatio = 1 - (totalMaintMargin / totalMarginBalance). 1.0 = nada usado.
     *
     * Fallback seguro: retorna `null` em qualquer erro (fail-closed).
     */
    override fun fetchAccountHealth(): CexAccountHealth? {
        return try {
            val response = signedGet("/fapi/v2/account", emptyMap(), baseUrl = FUTURES_BASE_URL)
            val root = objectMapper.readValue(response, BinanceFuturesAccountResponse::class.java)
            val equity = root.totalMarginBalance?.toBigDecimalOrNull() ?: return null
            val mmr = root.totalMaintMargin?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val upl = root.totalUnrealizedProfit?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val marginRatio = if (equity <= BigDecimal.ZERO) BigDecimal.ZERO
            else BigDecimal.ONE
                .subtract(mmr.divide(equity, 8, RoundingMode.HALF_UP))
                .max(BigDecimal.ZERO)
                .min(BigDecimal.ONE)
            CexAccountHealth(
                exchangeId           = exchangeId(),
                accountEquityUsd     = equity,
                maintenanceMarginUsd = mmr,
                marginRatio          = marginRatio,
                unrealizedPnlUsd     = upl,
            )
        } catch (e: Exception) {
            log.warn("[CEX][HEALTH] Falha ao ler saúde da conta Binance: {}", e.message)
            null
        }
    }

    override fun fetchOpenPositions(): List<com.uniswap.lab.domain.models.CexPositionRisk> {
        return try {
            val response = signedGet("/fapi/v2/positionRisk", emptyMap(), baseUrl = FUTURES_BASE_URL)
            val root = objectMapper.readValue(response, Array<BinancePositionRiskResponse>::class.java)
            val now = System.currentTimeMillis()
            
            root.mapNotNull { row ->
                val sym = row.symbol ?: return@mapNotNull null
                val amt = row.positionAmt?.toBigDecimalOrNull() ?: return@mapNotNull null
                if (amt.signum() == 0) return@mapNotNull null
                // Em hedge mode (dualSidePosition=true), `/fapi/v2/positionRisk` retorna
                // até duas linhas por symbol (LONG + SHORT). O id precisa incluir
                // `positionSide` para evitar colisão no upsert (perderia uma das pernas).
                // BOTH = one-way mode (default histórico).
                val sideTag = (row.positionSide ?: "BOTH").uppercase()
                com.uniswap.lab.domain.models.CexPositionRisk(
                    id               = "${exchangeId()}_${sym}_$sideTag",
                    exchangeId       = exchangeId(),
                    symbol           = sym,
                    positionAmt      = amt,
                    entryPrice       = row.entryPrice?.toBigDecimalOrNull()       ?: BigDecimal.ZERO,
                    markPrice        = row.markPrice?.toBigDecimalOrNull()        ?: BigDecimal.ZERO,
                    liquidationPrice = row.liquidationPrice?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    unRealizedProfit = row.unRealizedProfit?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    leverage         = row.leverage?.toIntOrNull() ?: 1,
                    isolatedMargin   = row.isolatedMargin?.toBigDecimalOrNull()   ?: BigDecimal.ZERO,
                    marginType       = row.marginType ?: "cross",
                    updateTime       = row.updateTime ?: now,
                )
            }
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Falha ao ler positionRisk da Binance: {}", e.message)
            emptyList()
        }
    }


    override fun getOrder(orderId: String, instId: String): CexOrderStatus {
        val params = mapOf("symbol" to instId, "orderId" to orderId)
        val response = signedGet("/api/v3/order", params)
        val root = objectMapper.readValue(response, BinanceOrderStatusResponse::class.java)
        return CexOrderStatus(
            orderId    = orderId,
            status     = root.status ?: "UNKNOWN",
            filledSize = root.executedQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
        )
    }

    override fun getOrderByClientId(clientOrderId: String, instId: String): CexOrderResult? {
        if (instId.isBlank()) return null
        val params = mapOf("symbol" to instId, "origClientOrderId" to clientOrderId)
        return try {
            val response = signedGet("/api/v3/order", params)
            val root = objectMapper.readValue(response, BinanceOrderStatusResponse::class.java)
            if (root.status != "FILLED") return null
            val fillSz = root.executedQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val avgPx  = if (fillSz > BigDecimal.ZERO)
                (root.cummulativeQuoteQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO)
                    .divide(fillSz, 8, RoundingMode.HALF_UP)
            else BigDecimal.ZERO
            CexOrderResult(
                orderId      = root.orderId?.toString() ?: "",
                filled       = true,
                filledSize   = fillSz,
                filledValue  = root.cummulativeQuoteQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
                avgFillPrice = avgPx,
                fee          = estimateFee(root.cummulativeQuoteQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO),
            )
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] getOrderByClientId falhou para {}: {}", clientOrderId, e.message)
            null
        }
    }

    override fun getBestBidAsk(productId: String): Pair<BigDecimal, BigDecimal> {
        return try {
            val isFutures = futuresSymbols.contains(productId.uppercase())
            val baseUrl = if (isFutures) FUTURES_BASE_URL else BASE_URL
            val path = if (isFutures) "/fapi/v1/ticker/bookTicker" else "/api/v3/ticker/bookTicker"
            val response = execute(
                Request.Builder().url("$baseUrl$path?symbol=$productId").get().build()
            )
            val root = objectMapper.readValue(response, BinanceBookTickerResponse::class.java)
            val bid = root.bidPrice?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val ask = root.askPrice?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            if (bid <= BigDecimal.ZERO || ask <= BigDecimal.ZERO) {
                log.warn("[CEX-BINANCE] Bid/Ask inválido para {} (bid={} ask={}) — retornando zero", productId, bid, ask)
            }
            bid to ask
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Falha ao obter bid/ask para {}: {}", productId, e.message)
            BigDecimal.ZERO to BigDecimal.ZERO
        }
    }

    override fun getTakerFeeRate(instType: String, instId: String): BigDecimal? {
        return try {
            if (instType.uppercase() == "SWAP" || instType.uppercase() == "FUTURES") {
                // Futures: usa /fapi/v1/commissionRate para taxa real de derivativos
                val params = mapOf("symbol" to instId)
                val response = signedGet("/fapi/v1/commissionRate", params, baseUrl = FUTURES_BASE_URL)
                val root = objectMapper.readTree(response)
                root.get("takerCommissionRate")?.asText()?.toBigDecimalOrNull()?.abs()
            } else {
                // SPOT: usa /api/v3/account
                val response = signedGet("/api/v3/account", emptyMap())
                val root = objectMapper.readValue(response, BinanceAccountResponse::class.java)
                // takerCommission está em basis points inteiros (ex: 10 = 0.10%)
                root.takerCommission?.let {
                    BigDecimal(it).divide(BigDecimal("10000"), 6, RoundingMode.HALF_UP)
                }
            }
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Falha ao consultar takerFeeRate (instType={}): {}", instType, e.message)
            null
        }
    }

    override fun getOrderBookDepth(productId: String, levels: Int): OrderBookDepth {
        return try {
            val limit = levels.coerceIn(1, 100)
            // Detecta se é contrato Futures (sufixo PERP-style ou roteamento via instType)
            val isFutures = futuresSymbols.contains(productId.uppercase())
            val baseUrl = if (isFutures) FUTURES_BASE_URL else BASE_URL
            val path = if (isFutures) "/fapi/v1/depth" else "/api/v3/depth"
            val response = execute(
                Request.Builder().url("$baseUrl$path?symbol=$productId&limit=$limit").get().build()
            )
            val root = objectMapper.readValue(response, BinanceDepthResponse::class.java)
            val bids = root.bids?.mapNotNull { row ->
                val price = row.getOrNull(0)?.toBigDecimalOrNull() ?: return@mapNotNull null
                val qty   = row.getOrNull(1)?.toBigDecimalOrNull() ?: return@mapNotNull null
                BookLevel(price, qty)
            }?.sortedByDescending { it.price } ?: emptyList()
            val asks = root.asks?.mapNotNull { row ->
                val price = row.getOrNull(0)?.toBigDecimalOrNull() ?: return@mapNotNull null
                val qty   = row.getOrNull(1)?.toBigDecimalOrNull() ?: return@mapNotNull null
                BookLevel(price, qty)
            }?.sortedBy { it.price } ?: emptyList()
            OrderBookDepth(bids, asks)
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Falha ao obter OrderBookDepth para {}: {}", productId, e.message)
            OrderBookDepth(emptyList(), emptyList())
        }
    }

    /**
     * Registra um símbolo como Futures para que [getOrderBookDepth] e [getBestBidAsk]
     * usem /fapi/ em vez de /api/. Chamado pelo PairEngineConfig ao registrar pares PERP.
     */
    fun registerFuturesSymbol(symbol: String) {
        futuresSymbols.add(symbol.uppercase())
    }

    override fun cancelOrder(orderId: String): Boolean {
        log.warn("[CEX-BINANCE] cancelOrder sem symbol não suportado — orderId={}", orderId)
        return false
    }

    /**
     * Cancela uma ordem por orderId + symbol na Binance.
     * Necessário para o algoritmo de order chasing (Maker Exit).
     */
    override fun cancelOrderWithSymbol(orderId: String, productId: String): Boolean {
        return try {
            val isFutures = futuresSymbols.contains(productId.uppercase())
            syncServerTime(isFutures)
            val baseUrl = if (isFutures) FUTURES_BASE_URL else BASE_URL
            val path = if (isFutures) "/fapi/v1/order" else "/api/v3/order"
            val params = mapOf("symbol" to productId, "orderId" to orderId)
            val timestamp = correctedTimestamp(isFutures)
            val queryWithTs = buildQueryString(
                params + mapOf("recvWindow" to RECV_WINDOW_MS.toString(), "timestamp" to timestamp)
            )
            val signature = hmacHex(queryWithTs, secretKey)
            val url = "$baseUrl$path?$queryWithTs&signature=$signature"
            val request = Request.Builder().url(url)
                .header("X-MBX-APIKEY", apiKey)
                .delete()
                .build()
            val response = httpClient.newCall(request).execute()
            val body = response.body?.string() ?: ""
            if (response.isSuccessful) {
                log.info("[CEX-BINANCE] Ordem {} cancelada com sucesso para {}", orderId, productId)
                true
            } else {
                // -2011 = "Unknown order" (já executada ou cancelada)
                if (body.contains("-2011")) {
                    log.debug("[CEX-BINANCE] Ordem {} já terminal (FILLED/CANCELED) para {}", orderId, productId)
                    false
                } else {
                    log.warn("[CEX-BINANCE] Falha ao cancelar ordem {} para {}: {}", orderId, productId, body)
                    false
                }
            }
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Exceção ao cancelar ordem {} para {}: {}", orderId, productId, e.message)
            false
        }
    }

    /**
     * Submete ordem LIMIT Post-Only (Maker) na Binance Futures.
     *
     * Binance Futures suporta `timeInForce=GTX` (Good-Till-Crossing / Post-Only):
     * a ordem é rejeitada automaticamente se cruzaria o spread imediatamente.
     * Garante execução como Maker (taxa tipicamente 0.00%-0.02%).
     *
     * Para SPOT, Binance não suporta Post-Only nativamente — retorna null (fallback para taker).
     */
    override fun placeLimitPostOnly(
        productId: String,
        side: String,
        baseSize: BigDecimal,
        price: BigDecimal,
        clientOrderId: String,
        tradeType: CexTradeType,
        reduceOnly: Boolean,
    ): CexOrderResult? {
        if (tradeType != CexTradeType.PERP) {
            log.debug("[CEX-BINANCE] Post-Only não suportado para SPOT — fallback para taker")
            return null
        }

        val sideUpper = side.uppercase()
        val quantity = baseSize.stripTrailingZeros().toPlainString()
        val params = mutableMapOf(
            "symbol"           to productId,
            "side"             to sideUpper,
            "type"             to "LIMIT",
            "quantity"         to quantity,
            "price"            to price.setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString(),
            "timeInForce"      to "GTX",   // Post-Only: rejeita se cruzaria o spread
            "newClientOrderId" to clientOrderId.take(36),
        )
        // Hedge mode positioning
        params["positionSide"] = if (reduceOnly) {
            if (sideUpper == "SELL") "LONG" else "SHORT"
        } else {
            if (sideUpper == "BUY") "LONG" else "SHORT"
        }
        if (reduceOnly) {
            params["reduceOnly"] = "true"
        }

        return try {
            val response = signedPost("/fapi/v1/order", params, baseUrl = FUTURES_BASE_URL)
            val root = objectMapper.readValue(response, BinanceOrderResponse::class.java)
            val orderId = root.orderId?.toString()
                ?: throw RuntimeException("Binance Futures Post-Only response missing orderId")

            if (root.status == "EXPIRED") {
                // GTX rejeição: preço cruzaria o spread — a ordem NÃO foi postada no book.
                // Retorna null: sinaliza ao MakerExitStrategy que deve buscar novo preço e resubmeter.
                // Semântica consistente: null = "ordem não está no book, reprice necessário".
                log.info("[CEX-BINANCE] Post-Only rejeitada (GTX expired) para {} — preço cruzaria spread", productId)
                return null
            }
            // Ordem aceita no book (filled=false → polling, filled=true → fill imediato)
            parseOrderResponse(root, isFutures = true)
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Post-Only falhou para {}: {}", productId, e.message)
            null
        }
    }

    /**
     * Lê o funding rate mais recente do contrato perpétuo via Binance Futures REST.
     *
     * GET https://fapi.binance.com/fapi/v1/fundingRate?symbol={productId}&limit=1
     * Retorna a taxa do último período de 8h (ex: 0.00015 = 0.015%).
     * Endpoint público — sem autenticação HMAC.
     */
    override fun getFundingRate(productId: String): BigDecimal? {
        return try {
            val response = execute(
                Request.Builder()
                    .url("$FUTURES_BASE_URL/fapi/v1/fundingRate?symbol=$productId&limit=1")
                    .get()
                    .build()
            )
            val root = objectMapper.readValue(response, Array<BinanceFundingRateEntry>::class.java)
            root.lastOrNull()?.fundingRate?.toBigDecimalOrNull()
        } catch (e: Exception) {
            log.warn("[CEX-BINANCE] Falha ao ler funding rate para {}: {}", productId, e.message)
            null
        }
    }

    // ─── Leverage & Margin Configuration ─────────────────────────────────────

    /**
     * Configura hedge mode (dual side position) na conta Binance Futures.
     * Necessário para delta-neutra — permite LONG e SHORT simultâneos.
     * Idempotente: retorna true se já configurado ou se configuração teve sucesso.
     */
    fun ensureHedgeMode(): Boolean {
        return try {
            val response = signedPost("/fapi/v1/positionSide/dual", mapOf("dualSidePosition" to "true"), baseUrl = FUTURES_BASE_URL)
            log.info("[CEX-BINANCE] Hedge mode (dualSidePosition=true) configurado: {}", response)
            true
        } catch (e: Exception) {
            // Código -4059 = "No need to change position side." (já configurado)
            if (e.message?.contains("-4059") == true) {
                log.info("[CEX-BINANCE] Hedge mode já ativo (dualSidePosition=true)")
                return true
            }
            log.error("[CEX-BINANCE] Falha ao configurar hedge mode: {}", e.message)
            false
        }
    }

    /**
     * Configura leverage para 1x em um símbolo Futures.
     * Obrigatório para delta-neutra — leverage > 1x expõe a liquidação.
     */
    fun setLeverage(symbol: String, leverage: Int = 1): Boolean {
        return try {
            val params = mapOf("symbol" to symbol, "leverage" to leverage.toString())
            val response = signedPost("/fapi/v1/leverage", params, baseUrl = FUTURES_BASE_URL)
            log.info("[CEX-BINANCE] Leverage {}x configurado para {}: {}", leverage, symbol, response)
            true
        } catch (e: Exception) {
            log.error("[CEX-BINANCE] Falha ao configurar leverage para {}: {}", symbol, e.message)
            false
        }
    }

    /**
     * Configura margin type para CROSSED em um símbolo Futures.
     * Cross-margin distribui margem entre posições — alinhado com a estratégia delta-neutra.
     */
    fun setMarginType(symbol: String, marginType: String = "CROSSED"): Boolean {
        return try {
            val params = mapOf("symbol" to symbol, "marginType" to marginType)
            val response = signedPost("/fapi/v1/marginType", params, baseUrl = FUTURES_BASE_URL)
            log.info("[CEX-BINANCE] Margin type {} configurado para {}: {}", marginType, symbol, response)
            true
        } catch (e: Exception) {
            // Código -4046 = "No need to change margin type." (já configurado)
            if (e.message?.contains("-4046") == true) {
                log.info("[CEX-BINANCE] Margin type {} já ativo para {}", marginType, symbol)
                return true
            }
            log.error("[CEX-BINANCE] Falha ao configurar margin type para {}: {}", symbol, e.message)
            false
        }
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    private fun pollOrderFill(
        orderId: String,
        symbol: String,
        maxAttempts: Int,
        delayMs: Long,
        baseUrl: String = BASE_URL,
    ): CexOrderResult {
        val isFutures = baseUrl == FUTURES_BASE_URL
        val orderPath = if (isFutures) "/fapi/v1/order" else "/api/v3/order"
        repeat(maxAttempts) { attempt ->
            val params = mapOf("symbol" to symbol, "orderId" to orderId)
            val root = objectMapper.readValue(
                signedGet(orderPath, params, baseUrl),
                BinanceOrderStatusResponse::class.java,
            )
            if (root.status in TERMINAL_STATUSES) {
                if (root.status == "FILLED") {
                    val fillSz = root.executedQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                    val quoteQty = root.cummulativeQuoteQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                    val avgPx = if (fillSz > BigDecimal.ZERO)
                        quoteQty.divide(fillSz, 8, RoundingMode.HALF_UP) else BigDecimal.ZERO
                    return CexOrderResult(
                        orderId      = orderId,
                        filled       = true,
                        filledSize   = fillSz,
                        filledValue  = quoteQty,
                        avgFillPrice = avgPx,
                        fee          = estimateFee(quoteQty, isFutures = isFutures),
                    )
                }
                throw RuntimeException("Binance order $orderId ended with status ${root.status}")
            }
            if (attempt < maxAttempts - 1) Thread.sleep(delayMs)
        }
        log.warn("[CEX-BINANCE] Order {} still not terminal after {} polls", orderId, maxAttempts)
        return CexOrderResult(
            orderId      = orderId,
            filled       = false,
            filledSize   = BigDecimal.ZERO,
            filledValue  = BigDecimal.ZERO,
            avgFillPrice = BigDecimal.ZERO,
            fee          = BigDecimal.ZERO,
        )
    }

    private fun parseOrderResponse(root: BinanceOrderResponse, isFutures: Boolean = false): CexOrderResult {
        val orderId = root.orderId?.toString() ?: ""
        val fillSz  = root.executedQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val quoteQty = root.cummulativeQuoteQty?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val avgPx = if (fillSz > BigDecimal.ZERO)
            quoteQty.divide(fillSz, 8, RoundingMode.HALF_UP) else BigDecimal.ZERO
        // Binance embute fee no fill qty — estimamos a partir da taxa taker da conta.
        val estimatedFee = estimateFee(quoteQty, isFutures = isFutures)
        return CexOrderResult(
            orderId      = orderId,
            filled       = root.status == "FILLED",
            filledSize   = fillSz,
            filledValue  = quoteQty,
            avgFillPrice = avgPx,
            fee          = estimatedFee,
        )
    }

    private fun signedGet(path: String, params: Map<String, String>, baseUrl: String = BASE_URL): String {
        val futures = baseUrl == FUTURES_BASE_URL
        return attemptSigned(futures) { ts ->
            val queryWithTs = buildQueryString(
                params + mapOf("recvWindow" to RECV_WINDOW_MS.toString(), "timestamp" to ts)
            )
            val signature = hmacHex(queryWithTs, secretKey)
            Request.Builder()
                .url("$baseUrl$path?$queryWithTs&signature=$signature")
                .header("X-MBX-APIKEY", apiKey)
                .get()
                .build()
        }
    }

    private fun signedPost(path: String, params: Map<String, String>, baseUrl: String = BASE_URL): String {
        val futures = baseUrl == FUTURES_BASE_URL
        val isOrderEndpoint = path.contains("/order")
        return attemptSigned(futures, retryOnRateLimit = !isOrderEndpoint) { ts ->
            val queryWithTs = buildQueryString(
                params + mapOf("recvWindow" to RECV_WINDOW_MS.toString(), "timestamp" to ts)
            )
            val signature = hmacHex(queryWithTs, secretKey)
            val body = "$queryWithTs&signature=$signature"
            Request.Builder()
                .url("$baseUrl$path")
                .header("X-MBX-APIKEY", apiKey)
                .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
        }
    }

    /**
     * Executa requisição assinada com retry automático ao detectar -1021 (clock drift).
     *
     * WSL2 pode derivar vários segundos após suspend/wake do host Windows. Quando o offset
     * pré-computado não cobre o drift atual, a Binance rejeita com -1021. Forçamos resync
     * e retentamos uma única vez — se o segundo request também falhar, a exceção propaga.
     *
     * Para endpoints de ordem (isOrderEndpoint=true), -1021 significa que a ordem foi
     * REJEITADA (nunca chegou ao book), portanto retentar é seguro — sem risco de duplicata.
     */
    private fun attemptSigned(
        futures: Boolean,
        retryOnRateLimit: Boolean = true,
        buildRequest: (timestamp: String) -> Request,
    ): String {
        syncServerTime(futures)
        return try {
            execute(buildRequest(correctedTimestamp(futures)), retryOnRateLimit)
        } catch (e: RuntimeException) {
            if (e.message?.contains("-1021") == true) {
                log.warn("[CEX-BINANCE] -1021 (timestamp à frente do servidor) — forçando resync e retentando")
                forceResync(futures)
                syncServerTime(futures)
                execute(buildRequest(correctedTimestamp(futures)), retryOnRateLimit)
            } else throw e
        }
    }

    /** Expira o TTL do cluster indicado para forçar resync na próxima chamada a [syncServerTime]. */
    private fun forceResync(futures: Boolean) {
        if (futures) futuresLastSyncMs = 0L else spotLastSyncMs = 0L
    }

    private fun get(path: String): String =
        execute(Request.Builder().url("$BASE_URL$path").get().build())

    /**
     * Executa request HTTP com retry para rate limits (HTTP 429).
     *
     * @param retryOnRateLimit false para endpoints de criação de ordem
     *   onde retry pode causar ordens duplicadas.
     */
    private fun execute(request: Request, retryOnRateLimit: Boolean = true): String {
        val maxRetries = if (retryOnRateLimit) 3 else 1
        val retryDelays = longArrayOf(500L, 1_000L, 2_000L)
        var lastException: RuntimeException? = null

        repeat(maxRetries) { attempt ->
            val response = httpClient.newCall(request).execute()
            val body = response.body?.string() ?: ""
            if (response.isSuccessful) return body
            if (response.code == 429) {
                val msg = "Binance API HTTP 429 for ${request.url}: $body"
                if (!retryOnRateLimit) {
                    log.warn("[CEX-BINANCE] HTTP 429 em order POST — NÃO retenta (risco de duplicata)")
                    throw RuntimeException(msg)
                }
                log.warn("[CEX-BINANCE] HTTP 429 rate limit na tentativa {} — backoff {}ms",
                    attempt + 1, retryDelays.getOrElse(attempt) { 2_000L })
                Thread.sleep(retryDelays.getOrElse(attempt) { 2_000L })
                lastException = RuntimeException(msg)
                return@repeat
            }
            throw RuntimeException("Binance API HTTP ${response.code} for ${request.url}: $body")
        }
        throw lastException ?: RuntimeException("Binance API rate limit exhausted for ${request.url}")
    }

    /** Cache separado da taxa taker de Futures (pode diferir significativamente do SPOT). */
    @Volatile private var cachedFuturesTakerRate: BigDecimal? = null
    @Volatile private var futuresTakerRateFetchedAtMs: Long = 0L

    /**
     * Estima a fee da Binance a partir da taxa taker da conta.
     * Cache de 1h para não fazer API call a cada trade.
     * Fallback: 0.1% (taker fee padrão sem BNB discount).
     *
     * @param isFutures true para usar o fee tier de Futures (tipicamente menor que SPOT)
     */
    private fun estimateFee(filledValueQuote: BigDecimal, isFutures: Boolean = false): BigDecimal {
        val now = System.currentTimeMillis()
        if (isFutures) {
            if (cachedFuturesTakerRate == null || now - futuresTakerRateFetchedAtMs > 3_600_000L) {
                try {
                    val response = signedGet("/fapi/v1/commissionRate", mapOf("symbol" to "ETHUSDT"), baseUrl = FUTURES_BASE_URL)
                    val root = objectMapper.readTree(response)
                    cachedFuturesTakerRate = root.get("takerCommissionRate")?.asText()
                        ?.toBigDecimalOrNull()?.abs() ?: BigDecimal("0.0004")
                    futuresTakerRateFetchedAtMs = now
                } catch (e: Exception) {
                    log.debug("[CEX-BINANCE] Falha ao buscar Futures takerCommissionRate — fallback 0.04%: {}", e.message)
                    if (cachedFuturesTakerRate == null) cachedFuturesTakerRate = BigDecimal("0.0004")
                }
            }
            return filledValueQuote.multiply(cachedFuturesTakerRate).setScale(4, RoundingMode.HALF_UP)
        }
        if (cachedTakerRate == null || now - takerRateFetchedAtMs > 3_600_000L) {
            try {
                val response = signedGet("/api/v3/account", emptyMap())
                val root = objectMapper.readValue(response, BinanceAccountResponse::class.java)
                cachedTakerRate = root.takerCommission?.let {
                    BigDecimal(it).divide(BigDecimal("10000"), 6, RoundingMode.HALF_UP)
                } ?: BigDecimal("0.001")
                takerRateFetchedAtMs = now
            } catch (e: Exception) {
                log.debug("[CEX-BINANCE] Falha ao buscar takerCommission — usando fallback 0.1%: {}", e.message)
                if (cachedTakerRate == null) cachedTakerRate = BigDecimal("0.001")
            }
        }
        return filledValueQuote.multiply(cachedTakerRate).setScale(4, RoundingMode.HALF_UP)
    }

    private fun buildQueryString(params: Map<String, String>): String =
        params.entries.joinToString("&") { "${it.key}=${it.value}" }

    private fun hmacHex(data: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    // ─── Response DTOs ────────────────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceOrderResponse(
        val orderId:              Long?   = null,
        val status:               String? = null,
        val executedQty:          String? = null,
        val cummulativeQuoteQty:  String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceOrderStatusResponse(
        val orderId:              Long?   = null,
        val status:               String? = null,
        val executedQty:          String? = null,
        val cummulativeQuoteQty:  String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceAccountResponse(
        val takerCommission: Int? = null,
        val balances: List<Balance>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class Balance(val asset: String = "", val free: String? = null)
    }

    /** Resposta de `/fapi/v2/account` (USD-M Futures). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceFuturesAccountResponse(
        val totalWalletBalance:        String? = null,
        val totalUnrealizedProfit:     String? = null,
        val totalMarginBalance:        String? = null,
        val totalMaintMargin:          String? = null,
        val availableBalance:          String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceDepthResponse(
        val bids: List<List<String>>? = null,
        val asks: List<List<String>>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceBookTickerResponse(
        val bidPrice: String? = null,
        val askPrice: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinanceFundingRateEntry(
        /** Taxa de financiamento por período de 8h (ex: "0.00015000"). */
        val fundingRate: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BinancePositionRiskResponse(
        val symbol: String? = null,
        /** Lado da posição em hedge mode: "LONG", "SHORT" ou "BOTH" (one-way mode). */
        val positionSide: String? = null,
        val positionAmt: String? = null,
        val entryPrice: String? = null,
        val markPrice: String? = null,
        val unRealizedProfit: String? = null,
        val liquidationPrice: String? = null,
        val leverage: String? = null,
        val isolatedMargin: String? = null,
        val marginType: String? = null,
        val updateTime: Long? = null
    )
}
