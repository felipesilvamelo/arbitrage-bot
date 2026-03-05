package com.uniswap.lab.core.exchange

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit

data class CexOrderResult(
    val orderId: String,
    val filled: Boolean,
    val filledSize: BigDecimal,
    val filledValue: BigDecimal,
    val avgFillPrice: BigDecimal,
    val fee: BigDecimal,
)

data class CexOrderStatus(
    val orderId: String,
    val status: String,
    val filledSize: BigDecimal,
)

/**
 * REST client para a Coinbase Advanced Trade API v3.
 *
 * Autenticação: **CDP API Key** — JWT assinado com EC P-256 (ES256).
 * O JSON da chave contém:
 *   "name"       → `organizations/{orgId}/apiKeys/{keyId}` (kid no JWT)
 *   "privateKey" → chave privada EC em formato PEM SEC1 (BEGIN EC PRIVATE KEY)
 *
 * Assinatura JWT:
 *   Header:  { alg:"ES256", kid:<keyName>, nonce:<hex16> }
 *   Payload: { sub:<keyName>, iss:"cdp", nbf:<epoch>, exp:<epoch+120>, uri:"METHOD api.coinbase.com/path" }
 *   Signature: ES256 convertida de DER → raw R‖S (64 bytes), Base64URL
 *
 * Todas as chamadas são bloqueantes — use thread pool quando necessário.
 */
class CoinbaseTradeClient(
    private val apiKey: String,
    apiSecret: String,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(CoinbaseTradeClient::class.java)

    companion object {
        private const val BASE_URL = "https://api.coinbase.com/api/v3/brokerage"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val TERMINAL_STATUSES = setOf("FILLED", "CANCELLED", "EXPIRED", "FAILED")
    }

    // Normaliza \n literais (vindas do .env) → newlines reais; carrega a chave EC na inicialização
    private val ecPrivateKey: ECPrivateKey = loadEcPrivateKey(apiSecret.replace("\\n", "\n"))

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .addInterceptor(JwtAuthInterceptor(apiKey, ecPrivateKey))
        .build()

    // ─── Public API ───────────────────────────────────────────────────────────

    /**
     * Envia uma ordem a mercado (IOC) na Coinbase.
     *
     * @param side          "BUY" ou "SELL"
     * @param baseSize      Quantidade em ETH — obrigatório para SELL
     * @param quoteSize     Quantidade em USD  — obrigatório para BUY
     * @param clientOrderId UUID para retries idempotentes
     */
    fun placeMarketOrder(
        productId: String,
        side: String,
        baseSize: BigDecimal?,
        quoteSize: BigDecimal?,
        clientOrderId: String,
    ): CexOrderResult {
        val orderConfig = when (side.uppercase()) {
            "SELL" -> mapOf("market_market_ioc" to mapOf(
                "base_size" to (baseSize ?: throw IllegalArgumentException("baseSize required for SELL"))
                    .stripTrailingZeros().toPlainString()
            ))
            "BUY"  -> mapOf("market_market_ioc" to mapOf(
                "quote_size" to (quoteSize ?: throw IllegalArgumentException("quoteSize required for BUY"))
                    .setScale(2, java.math.RoundingMode.DOWN).toPlainString()
            ))
            else   -> throw IllegalArgumentException("side must be BUY or SELL, got: $side")
        }

        val bodyJson = objectMapper.writeValueAsString(mapOf(
            "client_order_id"     to clientOrderId,
            "product_id"          to productId,
            "side"                to side.uppercase(),
            "order_configuration" to orderConfig,
        ))

        val response = post("/orders", bodyJson)
        val root = objectMapper.readValue(response, PlaceOrderResponse::class.java)

        if (!root.success) {
            val errMsg = root.errorResponse?.preview_failure_reason
                ?: root.errorResponse?.failure_reason
                ?: "unknown error"
            throw RuntimeException("Coinbase order placement failed: $errMsg")
        }

        val orderId = root.successResponse?.order_id
            ?: throw RuntimeException("Coinbase response missing order_id")

        return pollOrderFill(orderId, maxAttempts = 5, delayMs = 200)
    }

    /**
     * Retorna o saldo disponível para [currency] (ex: "ETH", "USD").
     * Retorna BigDecimal.ZERO se a conta não for encontrada.
     */
    fun getAccountBalance(currency: String): BigDecimal {
        val root = objectMapper.readValue(get("/accounts"), AccountsResponse::class.java)
        return root.accounts
            ?.firstOrNull { it.currency.equals(currency, ignoreCase = true) }
            ?.available_balance?.value?.toBigDecimalOrNull()
            ?: BigDecimal.ZERO
    }

    fun getOrder(orderId: String): CexOrderStatus {
        val root = objectMapper.readValue(get("/orders/historical/$orderId"), GetOrderResponse::class.java)
        val order = root.order ?: throw RuntimeException("Order $orderId not found in response")
        return CexOrderStatus(
            orderId    = order.order_id,
            status     = order.status,
            filledSize = order.filled_size?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
        )
    }

    /**
     * Retorna o melhor bid e ask da Coinbase para [productId].
     * @return Par (bid, ask) em BigDecimal, ou (ZERO, ZERO) se indisponível.
     */
    fun getBestBidAsk(productId: String): Pair<BigDecimal, BigDecimal> {
        return try {
            val resp = objectMapper.readValue(
                get("/best_bid_ask?product_ids=$productId"),
                BestBidAskResponse::class.java,
            )
            val book = resp.pricebooks?.firstOrNull()
            val bid  = book?.bids?.firstOrNull()?.price?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            val ask  = book?.asks?.firstOrNull()?.price?.toBigDecimalOrNull() ?: BigDecimal.ZERO
            bid to ask
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao obter best_bid_ask para {}: {}", productId, e.message)
            BigDecimal.ZERO to BigDecimal.ZERO
        }
    }

    /**
     * Consulta o fee tier atual da conta via `/api/v3/brokerage/transaction_summary`.
     * @return taker fee rate como BigDecimal (ex: 0.0075 para 0.75%), ou null em caso de erro.
     */
    fun getTakerFeeRate(): BigDecimal? {
        return try {
            val root = objectMapper.readValue(get("/transaction_summary"), TransactionSummaryResponse::class.java)
            root.feeTier?.takerFeeRate?.toBigDecimalOrNull()
        } catch (e: Exception) {
            log.warn("[CEX] Falha ao consultar transaction_summary: {}", e.message)
            null
        }
    }

    fun cancelOrder(orderId: String): Boolean {
        val bodyJson = objectMapper.writeValueAsString(mapOf("order_ids" to listOf(orderId)))
        val root = objectMapper.readValue(post("/orders/batch_cancel", bodyJson), CancelOrdersResponse::class.java)
        return root.results?.any { it.order_id == orderId && it.success } ?: false
    }

    /**
     * Consulta a Coinbase pelo [clientOrderId] local (UUID enviado na ordem).
     * Retorna [CexOrderResult] se a ordem foi FILLED, null caso contrário (não encontrada ou outro status).
     */
    fun getOrderByClientId(clientOrderId: String): CexOrderResult? {
        val encodedId = java.net.URLEncoder.encode(clientOrderId, "UTF-8")
        val root = objectMapper.readValue(
            get("/orders/historical/batch?client_order_ids[0]=$encodedId"),
            BatchOrdersResponse::class.java,
        )
        val order = root.orders?.firstOrNull { it.client_order_id == clientOrderId }
            ?: return null
        if (order.status != "FILLED") return null
        return CexOrderResult(
            orderId      = order.order_id,
            filled       = true,
            filledSize   = order.filled_size?.toBigDecimalOrNull()          ?: BigDecimal.ZERO,
            filledValue  = order.filled_value?.toBigDecimalOrNull()         ?: BigDecimal.ZERO,
            avgFillPrice = order.average_filled_price?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
            fee          = order.total_fees?.toBigDecimalOrNull()            ?: BigDecimal.ZERO,
        )
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    private fun pollOrderFill(orderId: String, maxAttempts: Int, delayMs: Long): CexOrderResult {
        repeat(maxAttempts) { attempt ->
            val root = objectMapper.readValue(get("/orders/historical/$orderId"), GetOrderResponse::class.java)
            val order = root.order

            if (order != null && order.status in TERMINAL_STATUSES) {
                if (order.status == "FILLED") {
                    return CexOrderResult(
                        orderId      = orderId,
                        filled       = true,
                        filledSize   = order.filled_size?.toBigDecimalOrNull()          ?: BigDecimal.ZERO,
                        filledValue  = order.filled_value?.toBigDecimalOrNull()         ?: BigDecimal.ZERO,
                        avgFillPrice = order.average_filled_price?.toBigDecimalOrNull() ?: BigDecimal.ZERO,
                        fee          = order.total_fees?.toBigDecimalOrNull()            ?: BigDecimal.ZERO,
                    )
                }
                throw RuntimeException(
                    "Coinbase order $orderId ended with status ${order.status} (filledSize=${order.filled_size})"
                )
            }

            if (attempt < maxAttempts - 1) Thread.sleep(delayMs)
        }

        val finalStatus = getOrder(orderId)
        log.warn("[CEX] Order {} still not terminal after {} polls — status={}", orderId, maxAttempts, finalStatus.status)
        return CexOrderResult(
            orderId      = orderId,
            filled       = false,
            filledSize   = finalStatus.filledSize,
            filledValue  = BigDecimal.ZERO,
            avgFillPrice = BigDecimal.ZERO,
            fee          = BigDecimal.ZERO,
        )
    }

    private fun get(path: String): String =
        execute(Request.Builder().url("$BASE_URL$path").get().build())

    private fun post(path: String, body: String): String =
        execute(Request.Builder().url("$BASE_URL$path").post(body.toRequestBody(JSON_MEDIA)).build())

    private fun execute(request: Request): String {
        val response: Response = httpClient.newCall(request).execute()
        val body = response.body?.string() ?: ""
        if (!response.isSuccessful) {
            throw RuntimeException("Coinbase API HTTP ${response.code} for ${request.url}: $body")
        }
        return body
    }

    // ─── CDP JWT Auth Interceptor ──────────────────────────────────────────────

    /**
     * Gera um JWT ES256 para cada requisição, conforme o padrão CDP da Coinbase.
     *
     * Header:  { alg:"ES256", kid:<keyName>, nonce:<16-hex> }
     * Payload: { sub:<keyName>, iss:"cdp", nbf:<epoch>, exp:<epoch+120>, uri:"METHOD api.coinbase.com/path" }
     * Assinatura: ECDSA P-256 convertida de DER para raw R‖S (64 bytes), codificada em Base64URL.
     */
    private class JwtAuthInterceptor(
        private val keyName: String,
        private val privateKey: ECPrivateKey,
    ) : Interceptor {

        private val rng = SecureRandom()

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val uri = "${req.method} api.coinbase.com${req.url.encodedPath}"
            val jwt = buildJwt(uri)
            val newReq = req.newBuilder()
                .header("Authorization", "Bearer $jwt")
                .header("Content-Type",  "application/json")
                .build()
            return chain.proceed(newReq)
        }

        private fun buildJwt(uri: String): String {
            val nonce = ByteArray(8).also { rng.nextBytes(it) }
                .joinToString("") { "%02x".format(it) }
            val now = Instant.now().epochSecond

            val header  = b64url("""{"alg":"ES256","kid":"$keyName","nonce":"$nonce"}""")
            val payload = b64url("""{"sub":"$keyName","iss":"cdp","nbf":$now,"exp":${now + 120},"uri":"$uri"}""")
            val sigInput = "$header.$payload"

            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(privateKey)
            signer.update(sigInput.toByteArray(Charsets.UTF_8))
            val rawSig = derToRaw(signer.sign())

            return "$sigInput.${b64url(rawSig)}"
        }

        /**
         * Converte assinatura DER (saída do Java) para formato raw R‖S (64 bytes) esperado pelo JWT ES256.
         * DER: 30 [len] 02 [rLen] [r...] 02 [sLen] [s...]
         */
        private fun derToRaw(der: ByteArray): ByteArray {
            var i = 1
            // pula o byte de comprimento do SEQUENCE (1 ou 2 bytes)
            if (der[i].toInt() and 0x80 != 0) i++ // long-form: pula o extra byte
            i++ // pula o byte de comprimento em si

            i++ // pula tag 0x02 (INTEGER r)
            val rLen = der[i++].toInt() and 0xFF
            val r = der.copyOfRange(i, i + rLen); i += rLen

            i++ // pula tag 0x02 (INTEGER s)
            val sLen = der[i++].toInt() and 0xFF
            val s = der.copyOfRange(i, i + sLen)

            return pad32(r) + pad32(s)
        }

        /** Garante exatamente 32 bytes: trim de leading zeros ou pad com zeros à esquerda. */
        private fun pad32(b: ByteArray): ByteArray = when {
            b.size == 32 -> b
            b.size >  32 -> b.copyOfRange(b.size - 32, b.size)
            else         -> ByteArray(32 - b.size) + b
        }

        private fun b64url(s: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

        private fun b64url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    // ─── EC Key Loader ────────────────────────────────────────────────────────

    /**
     * Carrega uma chave privada EC P-256 a partir de PEM no formato SEC1
     * ("BEGIN EC PRIVATE KEY"), sem dependência de BouncyCastle.
     *
     * Estrutura DER SEC1 para P-256:
     *   30 [len] 02 01 01 04 20 [32 bytes chave] [OID opcional] [pubkey opcional]
     */
    private fun loadEcPrivateKey(pem: String): ECPrivateKey {
        val b64 = pem
            .replace("-----BEGIN EC PRIVATE KEY-----", "")
            .replace("-----END EC PRIVATE KEY-----", "")
            .replace("\n", "").replace("\r", "").trim()

        val der = Base64.getDecoder().decode(b64)

        // Offset 5 = após SEQUENCE(tag+len) + INTEGER(tag+len+val=1) → OCTET STRING tag
        // Offset 6 = comprimento da octet string (deve ser 0x20 = 32 para P-256)
        // Offset 7 = início dos bytes da chave privada
        require(der.size >= 39 && der[0] == 0x30.toByte() && der[5] == 0x04.toByte()) {
            "PEM inválido: formato SEC1 EC esperado (BEGIN EC PRIVATE KEY)"
        }
        val keyLen = der[6].toInt() and 0xFF
        val rawKey = der.copyOfRange(7, 7 + keyLen)

        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        val ecSpec = params.getParameterSpec(ECParameterSpec::class.java)
        val keySpec = ECPrivateKeySpec(BigInteger(1, rawKey), ecSpec)
        return KeyFactory.getInstance("EC").generatePrivate(keySpec) as ECPrivateKey
    }

    // ─── Response DTOs ────────────────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class PlaceOrderResponse(
        val success: Boolean = false,
        @JsonProperty("success_response") val successResponse: SuccessOrderRef? = null,
        @JsonProperty("error_response")   val errorResponse:   ErrorOrderRef?   = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class SuccessOrderRef(val order_id: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ErrorOrderRef(
        val preview_failure_reason: String? = null,
        val failure_reason: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GetOrderResponse(val order: OrderDetail? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OrderDetail(
        val order_id: String = "",
        val client_order_id: String = "",
        val status: String = "",
        val filled_size: String? = null,
        val filled_value: String? = null,
        val average_filled_price: String? = null,
        val total_fees: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BatchOrdersResponse(val orders: List<OrderDetail>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AccountsResponse(val accounts: List<AccountDetail>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AccountDetail(
        val currency: String = "",
        val available_balance: BalanceValue? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BalanceValue(val value: String = "0")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CancelOrdersResponse(val results: List<CancelResult>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CancelResult(val success: Boolean = false, val order_id: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TransactionSummaryResponse(
        @JsonProperty("fee_tier") val feeTier: FeeTier? = null,
    ) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class FeeTier(
            @JsonProperty("pricing_tier")   val pricingTier:  String? = null,
            @JsonProperty("taker_fee_rate") val takerFeeRate: String? = null,
            @JsonProperty("maker_fee_rate") val makerFeeRate: String? = null,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BestBidAskResponse(val pricebooks: List<Pricebook>? = null) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class Pricebook(val bids: List<PriceLevel>? = null, val asks: List<PriceLevel>? = null)
        @JsonIgnoreProperties(ignoreUnknown = true)
        data class PriceLevel(val price: String? = null)
    }
}
