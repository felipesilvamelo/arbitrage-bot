package com.uniswap.lab.cex

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.domain.models.CexTradeType
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * REST client para a OKX API v5.
 *
 * Autenticação: HMAC-SHA256 com headers:
 *   OK-ACCESS-KEY, OK-ACCESS-SIGN, OK-ACCESS-TIMESTAMP, OK-ACCESS-PASSPHRASE
 *
 * Pré-imagem da assinatura: timestamp + METHOD + requestPath + body
 */
class OkxTradeClient(
    private val apiKey: String,
    private val secretKey: String,
    private val passphrase: String,
    private val objectMapper: ObjectMapper,
) : CexTradeClient {

    override fun exchangeId(): String = "OKX"

    private val log = LoggerFactory.getLogger(OkxTradeClient::class.java)

    companion object {
        private const val BASE_URL = "https://www.okx.com"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val TERMINAL_STATUSES = setOf("filled", "cancelled", "mmp_canceled")
        /** TTL do cache de ctVal (contract value) — 24h para detectar alterações de manutenção. */
        private const val CT_VAL_TTL_MS = 24L * 60 * 60 * 1_000

        /**
         * OkHttpClient público compartilhado para endpoints sem autenticação (funding rate, instruments).
         * Estático para evitar resource leak — criação por chamada gerava pool de threads sem controle.
         */
        private val PUBLIC_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** Cache de ctVal (valor de 1 contrato em unidades do token base) por productId SWAP.
     *  Busca lazy via /api/v5/public/instruments — TTL de 24h para detectar alterações de ctVal
     *  que a OKX pode aplicar em manutenções programadas. */
    private data class CachedCtVal(val value: BigDecimal, val fetchedAtMs: Long)
    private val contractValueCache = java.util.concurrent.ConcurrentHashMap<String, CachedCtVal>()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .addInterceptor(HmacAuthInterceptor(apiKey, secretKey, passphrase))
        .build()

    // ─── Public API ───────────────────────────────────────────────────────────

    override fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
        tradeType: CexTradeType,
        reduceOnly: Boolean,
        priceLimit: BigDecimal?,
    ): CexOrderResult {
        val sideLower = side.lowercase()
        // Se priceLimit fornecido, usa limit IOC (fill imediato ou cancel) em vez de market.
        // Protege contra slippage quando o book afina entre quote e execução.
        val ordType = if (priceLimit != null) "limit" else "market"
        val bodyMap = mutableMapOf<String, Any>(
            "instId"  to productId,
            "side"    to sideLower,
            "ordType" to ordType,
            "clOrdId" to clientOrderId,
        )
        if (priceLimit != null) {
            bodyMap["px"]    = priceLimit.setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            bodyMap["force"] = "ioc"   // Immediate-Or-Cancel: preenche o que puder, cancela o resto
        }

        if (tradeType == CexTradeType.PERP) {
            // Contrato perpétuo (SWAP): cross-margin.
            //
            // OKX hedge mode exige posSide alinhado com a POSIÇÃO, não com o side da ordem:
            //   Abrir LONG:  side=buy,  posSide=long
            //   Fechar LONG: side=sell, posSide=long   (reduceOnly=true)
            //   Abrir SHORT: side=sell, posSide=short
            //   Fechar SHORT: side=buy, posSide=short  (reduceOnly=true)
            //
            // Quando reduceOnly=true (fechamento), o posSide deve indicar a posição existente
            // que se quer reduzir — ou seja, o oposto do mapping de abertura.
            bodyMap["tdMode"]     = "cross"
            bodyMap["posSide"]    = if (reduceOnly) {
                // Fechando: sell fecha LONG, buy fecha SHORT
                if (sideLower == "sell") "long" else "short"
            } else {
                // Abrindo: sell abre SHORT, buy abre LONG
                if (sideLower == "sell") "short" else "long"
            }
            bodyMap["reduceOnly"] = reduceOnly.toString()

            // sz deve ser em número de contratos, não em unidades do token.
            // ctVal = valor de 1 contrato em unidades do token base (ex: 0.01 ETH para ETH-USDT-SWAP).
            // Sem esta conversão, ordens podem ter 100× o tamanho pretendido ou ser rejeitadas.
            val rawSize = baseSize ?: quoteSize
                ?: throw IllegalArgumentException("baseSize or quoteSize required for PERP")
            val ctVal   = getOrRefreshCtVal(productId)
            val contracts = if (ctVal > BigDecimal.ZERO)
                rawSize.divide(ctVal, 0, RoundingMode.DOWN)
            else
                rawSize.setScale(0, RoundingMode.DOWN)
            bodyMap["sz"] = contracts.toPlainString()
        } else {
            // SPOT: execução física
            bodyMap["tdMode"] = "cash"
            when (sideLower) {
                "sell" -> bodyMap["sz"] = (baseSize
                    ?: throw IllegalArgumentException("baseSize required for SELL"))
                    .stripTrailingZeros().toPlainString()
                "buy"  -> {
                    bodyMap["sz"]     = (quoteSize
                        ?: throw IllegalArgumentException("quoteSize required for BUY"))
                        .setScale(2, RoundingMode.DOWN).toPlainString()
                    bodyMap["tgtCcy"] = "quote_ccy"  // sz em USDT
                }
                else   -> throw IllegalArgumentException("side must be buy or sell, got: $side")
            }
        }

        val bodyJson = objectMapper.writeValueAsString(bodyMap)
        val response = postOrder("/api/v5/trade/order", bodyJson)
        val root = objectMapper.readValue(response, OkxPlaceOrderResponse::class.java)

        if (root.code != "0") {
            throw RuntimeException("OKX order placement failed: code=${root.code} msg=${root.msg}")
        }
        val data = root.data?.firstOrNull()
            ?: throw RuntimeException("OKX response missing data")
        if (data.sCode != "0") {
            throw RuntimeException("OKX order rejected: sCode=${data.sCode} sMsg=${data.sMsg}")
        }
        val orderId = data.ordId ?: throw RuntimeException("OKX response missing ordId")

        return pollOrderFill(orderId, productId, maxAttempts = 10, delayMs = 500)
    }

    override fun getAccountBalance(currency: String): BigDecimal {
        // OKX não tem conta "USD" — mapeia para USDT; qualquer outra moeda é buscada diretamente
        val ccy = if (currency.equals("USD", ignoreCase = true)) "USDT" else currency
        val response = get("/api/v5/account/balance?ccy=$ccy")
        val root = objectMapper.readValue(response, OkxBalanceResponse::class.java)
        val detail = root.data?.firstOrNull()?.details
            ?.firstOrNull { it.ccy.equals(ccy, ignoreCase = true) }
        return detail?.availBal?.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    /**
     * Lê snapshot agregado de equity, margem e PnL não realizado via `/api/v5/account/balance`
     * (sem filtro de moeda — retorna dados agregados da conta).
     *
     * Padronização do `marginRatio` (Onda 2 — leverage 2x):
     *   Usa a **mesma fórmula da Binance** — `1 - (mmr / equity)` — e ignora o campo
     *   `mgnRatio` bruto da OKX. Motivação: OKX retorna `mgnRatio` em escala aberta
     *   (valores > 1.0 em contas saudáveis), enquanto Binance retorna razão normalizada
     *   0..1. Manter as duas semânticas simultaneamente tornava o threshold único
     *   (`minFreeMarginRatio=0.30`) inconsistente entre exchanges. Agora ambas reportam
     *   na mesma escala: `1.0 = 0% utilizado`, `0.0 = liquidação iminente`.
     *
     * Fail-closed: retorna `null` em qualquer erro (parse, HTTP, equity inválido).
     */
    override fun fetchAccountHealth(): CexAccountHealth? {
        return try {
            val response = get("/api/v5/account/balance")
            val root = objectMapper.readValue(response, OkxBalanceResponse::class.java)
            if (root.code != "0") {
                log.warn("[CEX][HEALTH] OKX /account/balance retornou code={}", root.code)
                return null
            }
            val data = root.data?.firstOrNull() ?: return null
            val equity = data.totalEq?.toBigDecimalOrNull() ?: return null
            val mmr = data.mmr?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val upl = data.upl?.toBigDecimalOrNull() ?: BigDecimal.ZERO

            // Fórmula unificada com Binance: marginRatio = 1 - (mmr / equity).
            // 1.0 = zero utilização; 0.0 = liquidação iminente.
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
            log.warn("[CEX][HEALTH] Falha ao ler saúde da conta OKX: {}", e.message)
            null
        }
    }

    /**
     * Busca posições abertas em contratos SWAP (perps) via `/api/v5/account/positions`.
     *
     * Retorna apenas linhas com `pos != 0` (OKX inclui linhas zeradas no response).
     * `pos` é quantidade de contratos — convertida para quantidade base multiplicando
     * por `ctVal` (contract value). [leverage] vem como string; default 1.
     *
     * Fail-closed: qualquer erro retorna lista vazia (chamador usa circuit breaker).
     */
    override fun fetchOpenPositions(): List<com.uniswap.lab.domain.models.CexPositionRisk> {
        return try {
            val response = get("/api/v5/account/positions?instType=SWAP")
            val root = objectMapper.readValue(response, OkxPositionsResponse::class.java)
            if (root.code != "0") {
                log.warn("[CEX][OKX] /account/positions retornou code={} msg={}", root.code, root.msg)
                return emptyList()
            }
            val now = System.currentTimeMillis()
            val data = root.data ?: return emptyList()

            data.mapNotNull { row ->
                val instId = row.instId ?: return@mapNotNull null
                val contracts = row.pos?.toBigDecimalOrNull() ?: return@mapNotNull null
                if (contracts.signum() == 0) return@mapNotNull null

                // Converte contratos → quantidade base (ETH, BTC, etc) usando ctVal.
                val ctVal = try { getOrRefreshCtVal(instId) } catch (_: Exception) { BigDecimal.ONE }
                // Em hedge mode (long_short_mode), `pos` é sempre positivo e `posSide` indica
                // direção. Normalizamos para a mesma semântica da Binance — short = negativo —
                // para que consumidores (monitor, view) possam derivar lado pelo sinal.
                val posSide = row.posSide?.lowercase() ?: "net"
                val signed = if (posSide == "short") contracts.negate() else contracts
                val positionAmtBase = signed.multiply(ctVal)

                // ID inclui posSide para evitar colisão em hedge mode (long + short
                // simultâneos no mesmo instId retornam linhas distintas).
                val sideTag = posSide.uppercase()
                com.uniswap.lab.domain.models.CexPositionRisk(
                    id               = "${exchangeId()}_${instId}_$sideTag",
                    exchangeId       = exchangeId(),
                    symbol           = instId,
                    positionAmt      = positionAmtBase,
                    entryPrice       = row.avgPx?.toBigDecimalOrNull()  ?: BigDecimal.ZERO,
                    markPrice        = row.markPx?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    liquidationPrice = row.liqPx?.toBigDecimalOrNull()  ?: BigDecimal.ZERO,
                    unRealizedProfit = row.upl?.toBigDecimalOrNull()    ?: BigDecimal.ZERO,
                    leverage         = row.lever?.toBigDecimalOrNull()?.toInt() ?: 1,
                    isolatedMargin   = row.imr?.toBigDecimalOrNull()    ?: BigDecimal.ZERO,
                    marginType       = row.mgnMode ?: "cross",
                    updateTime       = row.uTime?.toLongOrNull() ?: now,
                )
            }
        } catch (e: Exception) {
            log.warn("[CEX][OKX] Falha ao ler posições abertas: {}", e.message)
            emptyList()
        }
    }

    /**
     * Consulta status de uma ordem por orderId.
     * [instId] deve ser fornecido — OKX exige o produto para consultar ordens.
     */
    override fun getOrder(orderId: String, instId: String): CexOrderStatus {
        require(instId.isNotBlank()) {
            "getOrder na OKX requer instId — forneça o cexTradingProductId do par"
        }
        val path = "/api/v5/trade/order?instId=$instId&ordId=$orderId"
        val response = get(path)
        val root = objectMapper.readValue(response, OkxGetOrderResponse::class.java)
        val data = root.data?.firstOrNull() ?: throw RuntimeException("Order $orderId not found")
        val status = if (data.state == "filled") "FILLED" else data.state ?: "UNKNOWN"
        return CexOrderStatus(
            orderId    = orderId,
            status     = status,
            filledSize = data.fillSz?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
        )
    }

    /**
     * Consulta resultado de uma ordem por clientOrderId.
     * [instId] deve ser fornecido — OKX exige o produto para consultar ordens.
     * Retorna null se não encontrada ou não preenchida.
     */
    override fun getOrderByClientId(clientOrderId: String, instId: String): CexOrderResult? {
        if (instId.isBlank()) return null
        val path = "/api/v5/trade/order?instId=$instId&clOrdId=$clientOrderId"
        val response = get(path)
        val root = objectMapper.readValue(response, OkxGetOrderResponse::class.java)
        val data = root.data?.firstOrNull() ?: return null
        if (data.state != "filled") return null
        val fee    = data.fee?.toBigDecimalOrNull()?.abs() ?: BigDecimal.ZERO
        val fillSz = data.fillSz?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        // avgPx é o preço médio ponderado por volume — mais preciso que fillPx (último fill)
        val avgPx  = data.avgPx?.toBigDecimalOrNull()?.takeIf { it > BigDecimal.ZERO }
            ?: data.fillPx?.toBigDecimalOrNull()
            ?: BigDecimal.ZERO
        return CexOrderResult(
            orderId      = data.ordId ?: "",
            filled       = true,
            filledSize   = fillSz,
            filledValue  = fillSz.multiply(avgPx),
            avgFillPrice = avgPx,
            fee          = fee,
        )
    }

    override fun getBestBidAsk(productId: String): Pair<BigDecimal, BigDecimal> {
        return try {
            val response = get("/api/v5/market/books?instId=$productId&sz=1")
            val root = objectMapper.readValue(response, OkxBooksResponse::class.java)
            val data = root.data?.firstOrNull()
            val bid = data?.bids?.firstOrNull()?.firstOrNull()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val ask = data?.asks?.firstOrNull()?.firstOrNull()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            bid to ask
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao obter books para {}: {}", productId, e.message)
            BigDecimal.ZERO to BigDecimal.ZERO
        }
    }

    /**
     * Consulta taxa taker real da OKX para o instType especificado.
     *
     * OKX API `/api/v5/account/trade-fee` distingue o parâmetro de filtro por instType:
     *   - SPOT / MARGIN  → parâmetro `instId`     (ex: ETH-USDT)
     *   - SWAP / FUTURES / OPTION → parâmetro `instFamily` (ex: ETH-USDT)
     *
     * Enviar `instId` para instType=SWAP retorna código 50016 ("instId and instType don't match").
     */
    override fun getTakerFeeRate(instType: String, instId: String): BigDecimal? {
        val queryParam = when (instType.uppercase()) {
            "SWAP", "FUTURES", "OPTION" -> "instFamily=$instId"
            else                        -> "instId=$instId"
        }
        return try {
            val response = get("/api/v5/account/trade-fee?instType=$instType&$queryParam")
            val root = objectMapper.readValue(response, OkxFeeRateResponse::class.java)
            if (root.code != "0") {
                log.warn("[CEX] trade-fee retornou code={} msg={}", root.code, root.msg)
                return null
            }
            val feeData = root.data?.firstOrNull()
            val taker = feeData?.effectiveTaker()?.toBigDecimalOrNull()?.abs()
            if (taker == null) log.warn("[CEX] trade-fee: taxa taker ausente — instType={} instId={}", instType, instId)
            taker
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao consultar trade-fee instType={}: {}", instType, e.message)
            null
        }
    }

    override fun getOrderBookDepth(productId: String, levels: Int): OrderBookDepth {
        return try {
            val response = get("/api/v5/market/books?instId=$productId&sz=$levels")
            val root = objectMapper.readValue(response, OkxBooksResponse::class.java)
            val data = root.data?.firstOrNull()
            val bids = data?.bids?.mapNotNull { row ->
                val price = row.getOrNull(0)?.toBigDecimalOrNull() ?: return@mapNotNull null
                val qty   = row.getOrNull(1)?.toBigDecimalOrNull() ?: return@mapNotNull null
                BookLevel(price, qty)
            }?.sortedByDescending { it.price } ?: emptyList()
            val asks = data?.asks?.mapNotNull { row ->
                val price = row.getOrNull(0)?.toBigDecimalOrNull() ?: return@mapNotNull null
                val qty   = row.getOrNull(1)?.toBigDecimalOrNull() ?: return@mapNotNull null
                BookLevel(price, qty)
            }?.sortedBy { it.price } ?: emptyList()
            OrderBookDepth(bids, asks)
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao obter OrderBookDepth para {}: {}", productId, e.message)
            OrderBookDepth(emptyList(), emptyList())
        }
    }

    override fun cancelOrder(orderId: String): Boolean {
        // OKX requer instId para cancelamento — não disponível neste contexto
        log.warn("[CEX] cancelOrder sem instId não suportado na OKX — orderId={}", orderId)
        return false
    }

    /**
     * Lê o funding rate atual do contrato perpétuo via endpoint público OKX.
     *
     * GET /api/v5/public/funding-rate?instId={productId}
     * Retorna a taxa por período de 8h (ex: 0.0001050 = 0.0105% a cada 8h).
     * Endpoint público — usa [PUBLIC_HTTP_CLIENT] estático (sem leak de connection pool).
     */
    override fun getFundingRate(productId: String): BigDecimal? {
        return try {
            val request = Request.Builder()
                .url("$BASE_URL/api/v5/public/funding-rate?instId=$productId")
                .get()
                .build()
            val body = PUBLIC_HTTP_CLIENT.newCall(request).execute().use { it.body?.string() ?: "" }
            val root = objectMapper.readValue(body, OkxFundingRateResponse::class.java)
            if (root.code != "0") {
                log.warn("[CEX] funding-rate OKX retornou code={} para {}", root.code, productId)
                return null
            }
            root.data?.firstOrNull()?.fundingRate?.toBigDecimalOrNull()
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao ler funding rate OKX para {}: {}", productId, e.message)
            null
        }
    }

    /**
     * Busca o valor de 1 contrato (ctVal) em unidades do token base para um instrumento SWAP.
     *
     * Ex: ETH-USDT-SWAP → ctVal = 0.01 (cada contrato vale 0.01 ETH).
     * Necessário para converter [baseSize] (em tokens) para número de contratos que a OKX espera no campo `sz`.
     *
     * Endpoint público — sem autenticação.
     * @return ctVal em BigDecimal, ou BigDecimal.ONE como fallback seguro (assume 1 token/contrato).
     */
    /** Retorna ctVal do cache se ainda válido (< 24h), ou busca fresh da API. */
    private fun getOrRefreshCtVal(productId: String): BigDecimal {
        val now = System.currentTimeMillis()
        val cached = contractValueCache[productId]
        if (cached != null && (now - cached.fetchedAtMs) < CT_VAL_TTL_MS) {
            return cached.value
        }
        val fresh = fetchContractValue(productId)
        contractValueCache[productId] = CachedCtVal(fresh, now)
        return fresh
    }

    internal fun fetchContractValue(productId: String): BigDecimal {
        return try {
            val request = Request.Builder()
                .url("$BASE_URL/api/v5/public/instruments?instType=SWAP&instId=$productId")
                .get()
                .build()
            val body = PUBLIC_HTTP_CLIENT.newCall(request).execute().use { it.body?.string() ?: "" }
            val root = objectMapper.readValue(body, OkxInstrumentsResponse::class.java)
            val ctVal = root.data?.firstOrNull()?.ctVal?.toBigDecimalOrNull()
            if (ctVal == null || ctVal <= BigDecimal.ZERO) {
                throw IllegalStateException(
                    "ctVal indisponível ou inválido para $productId — " +
                    "ordem PERP bloqueada para evitar sizing incorreto"
                )
            } else {
                log.info("[CEX] ctVal para {}: {} unidades/contrato", productId, ctVal.stripTrailingZeros().toPlainString())
                ctVal
            }
        } catch (e: IllegalStateException) {
            throw e  // propaga sem mascarar
        } catch (e: Exception) {
            throw IllegalStateException(
                "Falha ao buscar ctVal para $productId: ${e.message} — " +
                "ordem PERP bloqueada para evitar sizing incorreto", e
            )
        }
    }

    /**
     * Busca o total de funding fees pagas para um instrumento SWAP desde [sinceMs] (epoch ms).
     *
     * OKX bills API: GET /api/v5/account/bills?instType=SWAP&instId={instId}&type=8&after={before}
     * type=8 = Funding fee.
     * Retorna a soma absoluta das fees pagas (valores negativos = pagamento; abs = custo).
     *
     * @param productId Instrumento SWAP (ex: "ETH-USDT-SWAP")
     * @param sinceMs   Timestamp epoch em ms do início da janela de busca
     * @return Total de funding fees em USDT (sempre positivo), ou ZERO se nenhuma fee encontrada.
     */
    internal fun fetchFundingBillsSince(productId: String, sinceMs: Long): BigDecimal {
        return try {
            // OKX bills "before" param = orderId do registro mais antigo a excluir (não timestamp).
            // Usamos begin/end params (Unix timestamp em ms) disponíveis na v5 bills endpoint.
            val path = "/api/v5/account/bills?instType=SWAP&instId=$productId&type=8&begin=$sinceMs"
            val response = get(path)
            val root = objectMapper.readValue(response, OkxBillsResponse::class.java)
            if (root.code != "0") {
                log.debug("[CEX] bills funding rate code={} para {}", root.code, productId)
                return BigDecimal.ZERO
            }
            root.data?.sumOf { bill ->
                bill.pnl?.toBigDecimalOrNull()?.abs() ?: BigDecimal.ZERO
            } ?: BigDecimal.ZERO
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao buscar funding bills para {}: {}", productId, e.message)
            BigDecimal.ZERO
        }
    }

    // ─── Leverage & Margin Configuration ─────────────────────────────────────

    /**
     * Configura leverage em um instrumento SWAP na OKX.
     * Obrigatório para delta-neutra — leverage > 1x expõe a liquidação.
     *
     * Em hedge mode (`long_short_mode`), a OKX exige `posSide` por chamada e aplica
     * o leverage individualmente a cada lado. Sem `posSide` em hedge mode o request
     * falha (code=51000) e a posição abre com leverage default da conta — risco
     * de liquidação prematura. Por isso, fazemos duas chamadas (long + short) e
     * só retornamos sucesso se ambas confirmarem.
     */
    fun setLeverage(instId: String, leverage: Int = 1): Boolean {
        val sides = listOf("long", "short")
        val results = sides.map { posSide -> setLeverageForSide(instId, leverage, posSide) }
        return results.all { it }
    }

    private fun setLeverageForSide(instId: String, leverage: Int, posSide: String): Boolean {
        return try {
            val body = objectMapper.writeValueAsString(mapOf(
                "instId"  to instId,
                "lever"   to leverage.toString(),
                "mgnMode" to "cross",
                "posSide" to posSide,
            ))
            val response = post("/api/v5/account/set-leverage", body)
            val root = objectMapper.readValue(response, OkxBaseResponse::class.java)
            if (root.code == "0") {
                log.info("[CEX-OKX] Leverage {}x configurado para {} ({})", leverage, instId, posSide)
                true
            } else {
                log.error(
                    "[CEX-OKX] Falha ao configurar leverage para {} ({}): code={} msg={}",
                    instId, posSide, root.code, root.msg,
                )
                false
            }
        } catch (e: Exception) {
            log.error("[CEX-OKX] Exceção ao configurar leverage para {} ({}): {}", instId, posSide, e.message)
            false
        }
    }

    /**
     * Lê o leverage atual de um instrumento SWAP na OKX.
     * Retorna o leverage inteiro ou null se indisponível.
     */
    fun getLeverage(instId: String): Int? {
        return try {
            val response = get("/api/v5/account/leverage-info?instId=$instId&mgnMode=cross")
            val root = objectMapper.readTree(response)
            if (root.get("code")?.asText() != "0") return null
            root.get("data")?.firstOrNull()?.get("lever")?.asText()?.toIntOrNull()
        } catch (e: Exception) {
            log.warn("[CEX-OKX] Falha ao ler leverage para {}: {}", instId, e.message)
            null
        }
    }

    /**
     * Configura a conta OKX para position mode "long_short_mode" (hedge mode).
     * Necessário para delta-neutra — permite LONG e SHORT simultâneos no mesmo instrumento.
     * Idempotente: se já configurado, OKX retorna code=0.
     */
    fun ensureHedgeMode(): Boolean {
        return try {
            val body = objectMapper.writeValueAsString(mapOf("posMode" to "long_short_mode"))
            val response = post("/api/v5/account/set-position-mode", body)
            val root = objectMapper.readValue(response, OkxBaseResponse::class.java)
            if (root.code == "0") {
                log.info("[CEX-OKX] Position mode long_short_mode (hedge) confirmado")
                true
            } else {
                // Code 59000 = already in long_short_mode
                if (root.msg.contains("already") || root.code == "59000") {
                    log.info("[CEX-OKX] Position mode long_short_mode já ativo")
                    return true
                }
                log.error("[CEX-OKX] Falha ao configurar hedge mode: code={} msg={}", root.code, root.msg)
                false
            }
        } catch (e: Exception) {
            log.error("[CEX-OKX] Exceção ao configurar hedge mode: {}", e.message)
            false
        }
    }

    fun cancelOrderWithInst(orderId: String, instId: String): Boolean {
        val bodyJson = objectMapper.writeValueAsString(mapOf("instId" to instId, "ordId" to orderId))
        return try {
            val response = post("/api/v5/trade/cancel-order", bodyJson)
            val root = objectMapper.readValue(response, OkxBaseResponse::class.java)
            root.code == "0"
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao cancelar ordem {}: {}", orderId, e.message)
            false
        }
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    private fun pollOrderFill(orderId: String, instId: String, maxAttempts: Int, delayMs: Long): CexOrderResult {
        repeat(maxAttempts) { attempt ->
            val path = "/api/v5/trade/order?instId=$instId&ordId=$orderId"
            val root = objectMapper.readValue(get(path), OkxGetOrderResponse::class.java)
            val data = root.data?.firstOrNull()

            if (data != null && data.state in TERMINAL_STATUSES) {
                if (data.state == "filled") {
                    val fee    = data.fee?.toBigDecimalOrNull()?.abs() ?: BigDecimal.ZERO
                    val fillSz = data.fillSz?.toBigDecimalOrNull() ?: BigDecimal.ZERO
                    // avgPx é o preço médio ponderado pela OKX — mais preciso que fillPx (último fill)
                    val avgPx  = data.avgPx?.toBigDecimalOrNull()?.takeIf { it > BigDecimal.ZERO }
                        ?: data.fillPx?.toBigDecimalOrNull()
                        ?: BigDecimal.ZERO
                    return CexOrderResult(
                        orderId      = orderId,
                        filled       = true,
                        filledSize   = fillSz,
                        filledValue  = fillSz.multiply(avgPx),
                        avgFillPrice = avgPx,
                        fee          = fee,
                    )
                }
                throw RuntimeException("OKX order $orderId ended with status ${data.state}")
            }

            if (attempt < maxAttempts - 1) Thread.sleep(delayMs)
        }

        log.warn("[CEX] Order {} still not terminal after {} polls", orderId, maxAttempts)
        return CexOrderResult(
            orderId      = orderId,
            filled       = false,
            filledSize   = BigDecimal.ZERO,
            filledValue  = BigDecimal.ZERO,
            avgFillPrice = BigDecimal.ZERO,
            fee          = BigDecimal.ZERO,
        )
    }

    private fun get(path: String): String =
        execute(Request.Builder().url("$BASE_URL$path").get().build())

    /**
     * POST para order endpoints — SEM retry de rate limit para evitar ordens duplicadas.
     * Se rate limit ocorrer após submissão, a ordem pode já ter sido processada.
     */
    private fun postOrder(path: String, body: String): String =
        execute(Request.Builder().url("$BASE_URL$path").post(body.toRequestBody(JSON_MEDIA)).build(), retryOnRateLimit = false)

    private fun post(path: String, body: String): String =
        execute(Request.Builder().url("$BASE_URL$path").post(body.toRequestBody(JSON_MEDIA)).build())

    /**
     * Executa request HTTP com retry para rate limits.
     *
     * @param retryOnRateLimit false para endpoints de criação de ordem (POST /trade/order)
     *   onde retry pode causar ordens duplicadas. Nesse caso, rate limit resulta em throw imediato.
     */
    private fun execute(request: Request, retryOnRateLimit: Boolean = true): String {
        val maxRetries = if (retryOnRateLimit) 3 else 1
        val retryDelays = longArrayOf(500L, 1_000L, 2_000L)
        var lastException: RuntimeException? = null

        repeat(maxRetries) { attempt ->
            val response: Response = httpClient.newCall(request).execute()
            val body = response.body?.string() ?: ""
            if (response.isSuccessful) {
                // Verifica rate limit a nível de aplicação OKX (code=50011/50013)
                if (body.contains("\"50011\"") || body.contains("\"50013\"")) {
                    val msg = "OKX rate limit (app-level) for ${request.url}: $body"
                    if (!retryOnRateLimit) {
                        log.warn("[CEX] OKX rate limit (app-level) em order POST — NÃO retenta (risco de duplicata)")
                        throw RuntimeException(msg)
                    }
                    log.warn("[CEX] OKX rate limit (app-level) na tentativa {} para {} — backoff {}ms",
                        attempt + 1, request.url.encodedPath, retryDelays.getOrElse(attempt) { 2_000L })
                    Thread.sleep(retryDelays.getOrElse(attempt) { 2_000L })
                    lastException = RuntimeException(msg)
                    return@repeat
                }
                return body
            }
            if (response.code == 429) {
                val msg = "OKX API HTTP 429 for ${request.url}: $body"
                if (!retryOnRateLimit) {
                    log.warn("[CEX] OKX HTTP 429 em order POST — NÃO retenta (risco de duplicata)")
                    throw RuntimeException(msg)
                }
                log.warn("[CEX] OKX HTTP 429 rate limit na tentativa {} para {} — backoff {}ms",
                    attempt + 1, request.url.encodedPath, retryDelays.getOrElse(attempt) { 2_000L })
                Thread.sleep(retryDelays.getOrElse(attempt) { 2_000L })
                lastException = RuntimeException(msg)
                return@repeat
            }
            throw RuntimeException("OKX API HTTP ${response.code} for ${request.url}: $body")
        }
        throw lastException ?: RuntimeException("OKX API rate limit exhausted for ${request.url}")
    }

    // ─── HMAC Auth Interceptor ────────────────────────────────────────────────

    private class HmacAuthInterceptor(
        private val apiKey: String,
        private val secretKey: String,
        private val passphrase: String,
    ) : Interceptor {

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            // OKX exige ISO-8601 com exatamente 3 casas decimais (milissegundos).
            // Instant.now().toString() pode gerar nano/microsegundos → code 50112.
            val timestamp = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()
            val method = req.method.uppercase()
            val path = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
            val body = req.body?.let {
                val buffer = okio.Buffer()
                it.writeTo(buffer)
                buffer.readUtf8()
            } ?: ""

            val preimage = "$timestamp$method$path$body"
            val sign = hmacBase64(preimage, secretKey)

            val newReq = req.newBuilder()
                .header("OK-ACCESS-KEY",       apiKey)
                .header("OK-ACCESS-SIGN",      sign)
                .header("OK-ACCESS-TIMESTAMP", timestamp)
                .header("OK-ACCESS-PASSPHRASE", passphrase)
                .header("Content-Type",        "application/json")
                .build()
            return chain.proceed(newReq)
        }

        private fun hmacBase64(data: String, key: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return Base64.getEncoder().encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
        }
    }

    // ─── Response DTOs ────────────────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxBaseResponse(val code: String = "", val msg: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxPlaceOrderResponse(
        val code: String = "",
        val msg: String = "",
        val data: List<PlaceOrderData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class PlaceOrderData(
            val ordId:  String? = null,
            val clOrdId: String? = null,
            val sCode:  String? = null,
            val sMsg:   String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxGetOrderResponse(val code: String = "", val data: List<OrderData>? = null) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class OrderData(
            val ordId:  String? = null,
            val state:  String? = null,
            val fillSz: String? = null,
            val fillPx: String? = null,
            val avgPx:  String? = null,  // preço médio ponderado (VWAP) do fill completo
            val fee:    String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxBalanceResponse(val code: String = "", val data: List<BalanceData>? = null) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class BalanceData(
            val details: List<CcyDetail>? = null,
            /** Equity total da conta em USD (somatório de todas as moedas). */
            val totalEq: String? = null,
            /** Margem de manutenção total agregada em USD. */
            val mmr: String? = null,
            /** PnL não realizado total em USD (pode ser negativo). */
            val upl: String? = null,
        )
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class CcyDetail(val ccy: String = "", val availBal: String? = null)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxBooksResponse(val code: String = "", val data: List<BookData>? = null) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class BookData(val bids: List<List<String>>? = null, val asks: List<List<String>>? = null)
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxFeeRateResponse(
        val code: String = "",
        val msg:  String = "",
        val data: List<FeeData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class FeeData(
            val taker:  String? = null,  // contratos coin-margined (inversos)
            val takerU: String? = null,  // contratos USDT-margined (lineares, ex: ETH-USDT-SWAP)
        ) {
            /** Retorna a taxa taker preferindo USDT-margined quando disponível. */
            fun effectiveTaker(): String? = takerU?.takeIf { it.isNotBlank() } ?: taker
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxFundingRateResponse(
        val code: String = "",
        val data: List<FundingRateData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class FundingRateData(
            /** Taxa de financiamento atual por período de 8h (ex: "0.0001050"). */
            val fundingRate: String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxInstrumentsResponse(
        val code: String = "",
        val data: List<InstrumentData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class InstrumentData(
            val instId:  String? = null,
            /** Valor de 1 contrato em unidades do token base (ex: "0.01" para ETH). */
            val ctVal:   String? = null,
            val ctMult:  String? = null,
            val lotSz:   String? = null,
            val minSz:   String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxPositionsResponse(
        val code: String = "",
        val msg:  String = "",
        val data: List<PositionData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class PositionData(
            /** Produto (ex: ETH-USDT-SWAP). */
            val instId:  String? = null,
            /** Modo de margem: "cross" ou "isolated". */
            val mgnMode: String? = null,
            /** Lado da posição em hedge mode: "long", "short" ou "net". */
            val posSide: String? = null,
            /** Quantidade de contratos (sempre positiva em hedge mode; sinal vem de posSide). */
            val pos:     String? = null,
            /** Preço médio de entrada. */
            val avgPx:   String? = null,
            /** Preço de marcação (mark). */
            val markPx:  String? = null,
            /** Preço estimado de liquidação. */
            val liqPx:   String? = null,
            /** PnL não realizado (em quote, geralmente USDT). */
            val upl:     String? = null,
            /** Alavancagem. */
            val lever:   String? = null,
            /** Margem isolada requerida. */
            val imr:     String? = null,
            /** Last update time em ms (string). */
            val uTime:   String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkxBillsResponse(
        val code: String = "",
        val data: List<BillData>? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class BillData(
            val instId: String? = null,
            val type:   String? = null,
            /** P&L do bill (negativo = pagamento feito, positivo = recebido). */
            val pnl:    String? = null,
        )
    }
}
