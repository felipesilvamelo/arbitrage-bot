package com.uniswap.lab.cex

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Testes invariantes do clock-sync do [BinanceTradeClient].
 *
 * Invariantes cobertas (causas do erro -1021 "Timestamp ahead of server time"):
 *  1. Clusters SPOT e FUTURES têm offsets independentes (não compartilham clock).
 *  2. Toda requisição assinada envia `recvWindow` como colchão de drift.
 *  3. O TTL de resync evita thrashing mas permite correção de drift dentro de minutos.
 *  4. Falha no sync é fail-open (não quebra a requisição subsequente).
 *
 * Usamos MockWebServer para interceptar as chamadas HTTP e inspecionar a query assinada.
 */
class BinanceTradeClientTimestampInvariantTest {

    private lateinit var spot: MockWebServer
    private lateinit var futures: MockWebServer
    private lateinit var client: BinanceTradeClient
    private val mapper = ObjectMapper()

    @BeforeEach
    fun setUp() {
        spot = MockWebServer().apply { start() }
        futures = MockWebServer().apply { start() }
        client = BinanceTradeClient(
            apiKey        = "test-key",
            secretKey     = "test-secret",
            objectMapper  = mapper,
            spotBaseUrl   = spot.url("/").toString().trimEnd('/'),
            futuresBaseUrl = futures.url("/").toString().trimEnd('/'),
        )
    }

    @AfterEach
    fun tearDown() {
        spot.shutdown()
        futures.shutdown()
    }

    // ── Invariante 1: offsets SPOT e FUTURES são independentes ───────────────

    @Test
    fun `should_useFuturesOffset_when_syncServerTimeCalledForFutures`() {
        val localNow = System.currentTimeMillis()
        // Servidor FUTURES reporta clock 2000ms à frente do local.
        futures.enqueue(timeResponse(localNow + 2_000L))

        client.syncServerTime(futures = true)

        val recorded = futures.takeRequest()
        assertThat(recorded.path).isEqualTo("/fapi/v1/time")
        // SPOT não deve ter recebido nenhuma chamada.
        assertThat(spot.requestCount).isEqualTo(0)
    }

    @Test
    fun `should_maintainSeparateOffsets_when_spotAndFuturesClocksDiverge`() {
        val localNow = System.currentTimeMillis()
        // SPOT 500ms adiantado, FUTURES 2000ms adiantado — divergência típica entre clusters.
        spot.enqueue(timeResponse(localNow + 500L))
        futures.enqueue(timeResponse(localNow + 2_000L))

        client.syncServerTime(futures = false)
        client.syncServerTime(futures = true)

        val spotOffset = readOffset("spotOffsetMs")
        val futuresOffset = readOffset("futuresOffsetMs")
        // Offsets devem refletir os clocks distintos de cada cluster (tolerância p/ RTT).
        assertThat(spotOffset).isBetween(300L, 700L)
        assertThat(futuresOffset).isBetween(1_800L, 2_200L)
        // Crucial: não devem ser iguais — se fossem, o bug do -1021 voltaria.
        assertThat(spotOffset).isNotEqualTo(futuresOffset)
    }

    // ── Invariante 2: recvWindow em toda query assinada ──────────────────────

    @Test
    fun `should_includeRecvWindow_when_sendingSignedRequestToFutures`() {
        val localNow = System.currentTimeMillis()
        // Primeira chamada: sync FUTURES (handshake), depois o /fapi/v2/account.
        futures.enqueue(timeResponse(localNow))
        futures.enqueue(MockResponse().setBody("""{"totalMarginBalance":"100","totalMaintMargin":"0","totalUnrealizedProfit":"0"}"""))

        client.fetchAccountHealth()

        val timeRequest = futures.takeRequest()
        assertThat(timeRequest.path).isEqualTo("/fapi/v1/time")
        val accountRequest = futures.takeRequest()
        assertThat(accountRequest.path).startsWith("/fapi/v2/account?")
        assertThat(accountRequest.path).contains("recvWindow=5000")
        assertThat(accountRequest.path).contains("timestamp=")
        assertThat(accountRequest.path).contains("signature=")
    }

    // ── Invariante 3: TTL de sync não dispara re-sync dentro da janela ──────

    @Test
    fun `should_notResync_when_calledTwiceWithinTtl`() {
        val localNow = System.currentTimeMillis()
        futures.enqueue(timeResponse(localNow))

        client.syncServerTime(futures = true)
        client.syncServerTime(futures = true)

        // Apenas um hit no endpoint de tempo — a segunda chamada deve ser no-op (TTL guard).
        assertThat(futures.requestCount).isEqualTo(1)
    }

    // ── Invariante 4: falha no sync não quebra a requisição assinada ────────

    @Test
    fun `should_fallbackToLocalClock_when_timeEndpointFails`() {
        // Sem enqueue: MockWebServer vai fechar a conexão → exceção no sync.
        futures.enqueue(MockResponse().setResponseCode(500))
        futures.enqueue(MockResponse().setBody("""{"totalMarginBalance":"100","totalMaintMargin":"0","totalUnrealizedProfit":"0"}"""))

        // Não deve lançar — falha no sync é fail-open (usa offset 0).
        val health = client.fetchAccountHealth()

        // A requisição ao /fapi/v2/account deve ocorrer mesmo sem sync bem-sucedido.
        assertThat(health).isNotNull
        assertThat(futures.requestCount).isEqualTo(2)
    }

    // ── Invariante 5: retry automático em -1021 (timestamp ahead) ───────────

    @Test
    fun `should_retryWithResync_when_1021ErrorReceived`() {
        val localNow = System.currentTimeMillis()
        // sync inicial (spotOffsetMs = localNow − serverTime)
        spot.enqueue(timeResponse(localNow))
        // primeira tentativa da conta → -1021 (offset insuficiente após drift WSL2)
        spot.enqueue(MockResponse().setResponseCode(400)
            .setBody("""{"code":-1021,"msg":"Timestamp for this request was 1000ms ahead of the server's time."}"""))
        // resync forçado — servidor 1500ms atrás do local para simular drift severo
        spot.enqueue(timeResponse(localNow - 1_500L))
        // segunda tentativa → sucesso
        spot.enqueue(MockResponse().setBody(
            """{"takerCommission":10,"balances":[{"asset":"USDT","free":"500.00"}]}"""))

        val balance = client.getAccountBalance("USDT")

        assertThat(balance).isEqualByComparingTo(java.math.BigDecimal("500.00"))
        // sync + account (falhou -1021) + resync + account (ok) = 4 requests
        assertThat(spot.requestCount).isEqualTo(4)
    }

    @Test
    fun `should_propagateException_when_retryAlsoFails1021`() {
        val localNow = System.currentTimeMillis()
        spot.enqueue(timeResponse(localNow))
        spot.enqueue(MockResponse().setResponseCode(400)
            .setBody("""{"code":-1021,"msg":"Timestamp for this request was 1000ms ahead of the server's time."}"""))
        spot.enqueue(timeResponse(localNow - 1_500L))
        spot.enqueue(MockResponse().setResponseCode(400)
            .setBody("""{"code":-1021,"msg":"Timestamp for this request was 1000ms ahead of the server's time."}"""))

        org.junit.jupiter.api.assertThrows<RuntimeException> {
            client.getAccountBalance("USDT")
        }.also { ex ->
            assertThat(ex.message).contains("-1021")
        }
        assertThat(spot.requestCount).isEqualTo(4)
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun timeResponse(serverTimeMs: Long): MockResponse =
        MockResponse().setBody("""{"serverTime":$serverTimeMs}""")

    /** Lê via reflexão a propriedade `@Volatile private var` indicada. */
    private fun readOffset(fieldName: String): Long {
        val field = BinanceTradeClient::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        return field.getLong(client)
    }
}
