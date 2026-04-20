package com.uniswap.lab.cex

import com.uniswap.lab.domain.models.CexTradeType
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap

/**
 * Cache assíncrono de Funding Rates para contratos perpétuos (PERP).
 *
 * Mantém um mapa em memória `exchangeId:productId → fundingRate` atualizado periodicamente
 * via @Scheduled (a cada 60s). O funding rate é fornecido pelas exchanges a cada 8h,
 * portanto 60s de latência de cache é completamente adequado para este dado.
 *
 * Exposição ao hot-path é exclusivamente via [getLatestFundingRate], que é O(1)
 * e nunca bloqueia. O refresh assíncrono nunca interfere com o ciclo de avaliação.
 *
 * Candidatos PERP são registados dinamicamente pelo engine durante o startup via
 * [registerPerpCandidate] — evita dependência no banco de dados neste serviço.
 */
@Service
class CexFundingRateService(
    private val cexClientRegistry: CexClientRegistry,
) {
    private val log = LoggerFactory.getLogger(CexFundingRateService::class.java)

    /** Cache em memória: "EXCHANGEID:productId" → taxa do último período de 8h. */
    private val cache = ConcurrentHashMap<String, BigDecimal>()

    /** Conjunto de candidatos PERP registados para polling. Thread-safe. */
    private val candidates = ConcurrentHashMap.newKeySet<CandidateKey>()

    /**
     * Flag de warm-up: true após o primeiro [refresh] que atualiza com sucesso pelo menos
     * um candidato registado. Permite ao hot-path distinguir "cache frio pós-boot" (fail-closed)
     * de "produto sem funding rate" (fail-open).
     */
    @Volatile
    private var warmedUp: Boolean = false

    private data class CandidateKey(val exchangeId: String, val productId: String)

    companion object {
        private fun cacheKey(exchangeId: String, productId: String) =
            "${exchangeId.uppercase()}:$productId"
    }

    /**
     * Regista um par (exchangeId, productId) do tipo PERP para monitoramento de funding rate.
     * Chamado pelo PairEngineConfig no startup para cada candidato PERP ativo.
     * Idempotente — chamadas duplicadas são ignoradas.
     */
    fun registerPerpCandidate(exchangeId: String, productId: String, tradeType: CexTradeType) {
        if (tradeType == CexTradeType.PERP) {
            candidates.add(CandidateKey(exchangeId.uppercase(), productId))
            log.info("[FUNDING-RATE] Candidato PERP registado: {}:{}", exchangeId, productId)
        }
    }

    /**
     * Leitura O(1) do funding rate em cache para uso no hot-path do ArbEngine.
     *
     * @return taxa por período de 8h, ou null se não disponível / não monitorado.
     *         O chamador deve combinar com [isWarmedUp] e [isRegisteredPerp] para
     *         decidir entre fail-closed (cache frio pós-boot) e fail-open (miss genuíno).
     */
    fun getLatestFundingRate(exchangeId: String, productId: String): BigDecimal? =
        cache[cacheKey(exchangeId, productId)]

    /**
     * Indica se o cache já passou por pelo menos uma rodada de [refresh] com sucesso.
     *
     * Usado pelo `PerpArbEngine` para bloquear trades PERP enquanto o cache estiver
     * completamente frio (primeiros ~60s pós-boot), evitando abrir posições cegas
     * ao funding rate atual.
     */
    fun isWarmedUp(): Boolean = warmedUp

    /**
     * Consulta se um produto (exchangeId:productId) foi registado como candidato PERP.
     * Usado para diferenciar "produto PERP com cache frio" (fail-closed) de
     * "produto que nem é PERP" (fail-open — retorna custo zero normalmente).
     */
    fun isRegisteredPerp(exchangeId: String, productId: String): Boolean =
        candidates.contains(CandidateKey(exchangeId.uppercase(), productId))

    /**
     * Atualiza o cache de funding rates para todos os candidatos PERP registados.
     * Executado em background a cada 60s — nunca bloqueia o hot-path.
     */
    @Scheduled(fixedDelay = 60_000)
    fun refresh() {
        if (candidates.isEmpty()) return
        var anySuccess = false
        for (candidate in candidates) {
            try {
                val client = cexClientRegistry.getClient(candidate.exchangeId) ?: continue
                val rate = client.getFundingRate(candidate.productId) ?: continue
                val key = cacheKey(candidate.exchangeId, candidate.productId)
                cache[key] = rate
                anySuccess = true
                log.debug("[FUNDING-RATE] {}:{} = {}", candidate.exchangeId, candidate.productId, rate)
            } catch (ex: Exception) {
                log.warn(
                    "[FUNDING-RATE] Falha ao atualizar {}:{}: {}",
                    candidate.exchangeId, candidate.productId, ex.message,
                )
            }
        }
        if (anySuccess && !warmedUp) {
            warmedUp = true
            log.info("[FUNDING-RATE] Cache aquecido — trades PERP liberados.")
        }
    }
}
