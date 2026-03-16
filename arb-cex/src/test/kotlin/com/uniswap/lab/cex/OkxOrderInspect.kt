package com.uniswap.lab.cex

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

fun main(args: Array<String>) {
    val apiKey     = System.getenv("OKX_API_KEY")     ?: error("OKX_API_KEY não definida")
    val secretKey  = System.getenv("OKX_SECRET_KEY")  ?: error("OKX_SECRET_KEY não definida")
    val passphrase = System.getenv("OKX_PASSPHRASE")  ?: error("OKX_PASSPHRASE não definida")

    val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .addInterceptor(SimpleHmacInterceptor(apiKey, secretKey, passphrase))
        .build()

    val instId = args.getOrElse(0) { "UNI-USDT" }
    val ordId  = args.getOrElse(1) { "3384093736619827200" }
    val url  = "https://www.okx.com/api/v5/trade/order?instId=$instId&ordId=$ordId"
    val req  = Request.Builder().url(url).get().build()
    val body = client.newCall(req).execute().use { it.body?.string() ?: "(empty)" }

    println(body)
}

private class SimpleHmacInterceptor(
    private val apiKey: String,
    private val secretKey: String,
    private val passphrase: String,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req       = chain.request()
        val timestamp = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()
        val method    = req.method.uppercase()
        val path      = req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: "")
        val body      = req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() } ?: ""
        val sign      = hmacBase64("$timestamp$method$path$body", secretKey)
        return chain.proceed(
            req.newBuilder()
                .header("OK-ACCESS-KEY",        apiKey)
                .header("OK-ACCESS-SIGN",       sign)
                .header("OK-ACCESS-TIMESTAMP",  timestamp)
                .header("OK-ACCESS-PASSPHRASE", passphrase)
                .header("Content-Type",         "application/json")
                .build()
        )
    }

    private fun hmacBase64(data: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }
}
