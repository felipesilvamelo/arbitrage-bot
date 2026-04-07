package com.uniswap.lab.app.adapter.onboarding

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.app.config.ExchangeProperties
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.onboarding.CexDiscoveryPort
import com.uniswap.lab.domain.onboarding.CexDiscoveryResult
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.net.URI
import java.net.HttpURLConnection

private val log = LoggerFactory.getLogger(RestCexDiscoveryAdapter::class.java)

/**
 * Adapter de descoberta de mercados CEX via OKX e Binance REST APIs públicas.
 *
 * Verifica, para cada exchange habilitada em [ExchangeProperties], se o par
 * TOKEN/USDT possui mercado ativo com status "live" (OKX) ou "TRADING" (Binance).
 *
 * OKX   → GET /api/v5/public/instruments?instType=SPOT&instId={SYMBOL}-USDT
 *          Campo "state" == "live" indica instrumento negociável.
 * Binance → GET /api/v3/exchangeInfo?symbol={SYMBOL}USDT
 *            Campo "status" == "TRADING" indica par ativo.
 *
 * Retorna apenas candidatos de exchanges habilitadas em `arbitrage.exchanges.*`.
 * Nunca lança exceção — retorna lista vazia em caso de falha de qualquer CEX.
 */
@Component
class RestCexDiscoveryAdapter(
    private val exchangeProperties: ExchangeProperties,
    private val objectMapper: ObjectMapper,
) : CexDiscoveryPort {

    override fun discoverCexCandidates(symbol: String): CexDiscoveryResult {
        val candidates = mutableListOf<CexExchangeConfig>()

        if (exchangeProperties.okx.enabled) {
            discoverOkx(symbol)?.let { candidates.add(it) }
        }
        if (exchangeProperties.binance.enabled) {
            discoverBinance(symbol)?.let { candidates.add(it) }
        }

        log.info(
            "cexDiscovery symbol={} exchanges_checked=[{}] found={}",
            symbol,
            buildList {
                if (exchangeProperties.okx.enabled) add("OKX")
                if (exchangeProperties.binance.enabled) add("BINANCE")
            }.joinToString(","),
            candidates.map { it.exchangeId },
        )

        return CexDiscoveryResult(candidates = candidates)
    }

    /**
     * Verifica suporte na OKX via endpoint público de instrumentos SPOT.
     * Retorna [CexExchangeConfig] se o par está ativo, null caso contrário.
     */
    private fun discoverOkx(symbol: String): CexExchangeConfig? {
        return try {
            val instId = "$symbol-USDT"
            val body = get("https://www.okx.com/api/v5/public/instruments?instType=SPOT&instId=$instId")
            val root = objectMapper.readTree(body)
            if (root["code"]?.asText() != "0") {
                log.debug("OKX: código de erro para {} — {}", instId, root["msg"]?.asText())
                return null
            }
            val instrument = root["data"]?.firstOrNull() ?: return null
            if (instrument["state"]?.asText() != "live") return null
            CexExchangeConfig(
                exchangeId = "OKX",
                productId  = instId,
                tradeType  = CexTradeType.SPOT,
            )
        } catch (e: Exception) {
            log.warn("OKX discovery falhou para {}: {}", symbol, e.message)
            null
        }
    }

    /**
     * Verifica suporte na Binance via endpoint público de informações de exchange.
     * Retorna [CexExchangeConfig] se o par está em negociação, null caso contrário.
     */
    private fun discoverBinance(symbol: String): CexExchangeConfig? {
        return try {
            val binanceSymbol = "${symbol}USDT"
            val body = get("https://api.binance.com/api/v3/exchangeInfo?symbol=$binanceSymbol")
            val root = objectMapper.readTree(body)
            val symbolInfo = root["symbols"]?.firstOrNull { it["symbol"]?.asText() == binanceSymbol }
                ?: return null
            if (symbolInfo["status"]?.asText() != "TRADING") return null
            CexExchangeConfig(
                exchangeId = "BINANCE",
                productId  = binanceSymbol,
                tradeType  = CexTradeType.SPOT,
            )
        } catch (e: Exception) {
            log.warn("Binance discovery falhou para {}: {}", symbol, e.message)
            null
        }
    }

    /** Executa GET HTTP simples usando java.net — sem dependência extra em arb-app. */
    private fun get(url: String): String {
        val conn = URI.create(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout    = 10_000
        conn.requestMethod  = "GET"
        conn.setRequestProperty("Accept", "application/json")
        return try {
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }
}
