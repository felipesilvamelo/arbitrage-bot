package com.uniswap.lab.core.discovery

import com.uniswap.lab.cex.CexMarketScannerPort
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.onboarding.OnboardNewPairUseCase
import com.uniswap.lab.core.onboarding.OnboardPairCommand
import mu.KotlinLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

private val log = KotlinLogging.logger {}

/**
 * Bot Caçador — Daemon de descoberta autônoma de pares de arbitragem.
 *
 * Executa periodicamente (padrão: a cada 4h) e:
 *  1. Varre os top tokens por volume 24h de cada CEX ativa ([CexMarketScannerPort]).
 *  2. Funde os resultados das exchanges, eliminando duplicatas por símbolo.
 *  3. Filtra tokens já presentes em [PairConfigProvider.allConfiguredPairs].
 *  4. Onboard cada token inédito com [enabled=true] via [OnboardNewPairUseCase].
 *
 * Ativado apenas quando `arbitrage.auto-discovery.enabled=true`.
 * Zero overhead quando desabilitado — nenhuma thread ou requisição extra.
 *
 * Invariantes:
 *  - Falhas individuais de token não interrompem o loop (best-effort).
 *  - Nunca onboarda tokens da lista [AutoDiscoveryProperties.excludeSymbols].
 *  - Respeita apenas as CEXs registradas via injeção de [CexMarketScannerPort].
 */
@Component
@ConditionalOnProperty("arbitrage.auto-discovery.enabled", havingValue = "true")
@EnableConfigurationProperties(AutoDiscoveryProperties::class)
class MarketDiscoveryJob(
    /** Scanners das exchanges ativas — injetados automaticamente pelo Spring. */
    private val scanners: List<CexMarketScannerPort>,
    private val pairConfigProvider: PairConfigProvider,
    private val onboardUseCase: OnboardNewPairUseCase,
    private val props: AutoDiscoveryProperties,
) {

    /**
     * Executa a varredura de mercado com intervalo configurável.
     *
     * Usa [fixedDelayString] para reprocessar somente após a varredura anterior concluir,
     * evitando sobreposição de execuções em janelas de baixa latência de API.
     */
    @Scheduled(fixedDelayString = "\${arbitrage.auto-discovery.interval-ms:14400000}",
               initialDelayString = "\${arbitrage.auto-discovery.initial-delay-ms:60000}")
    fun discover() {
        if (scanners.isEmpty()) {
            log.warn { "[CAÇADOR] Nenhum scanner CEX disponível — auto-discovery ignorado." }
            return
        }

        log.info { "[CAÇADOR] Iniciando varredura de mercados (topN=${props.topN}, instType=${props.instType}, exchanges=${scanners.map { it.exchangeId() }})" }

        // 1. Coleta top tokens de todas as exchanges disponíveis
        val allTokens = scanners.flatMap { scanner ->
            try {
                val tokens = scanner.fetchTopTokensByVolume(props.instType, props.topN)
                log.info { "[CAÇADOR] ${scanner.exchangeId()}: ${tokens.size} token(s) coletados" }
                tokens
            } catch (e: Exception) {
                log.warn { "[CAÇADOR] Falha ao varrer ${scanner.exchangeId()}: ${e.message}" }
                emptyList()
            }
        }

        if (allTokens.isEmpty()) {
            log.warn { "[CAÇADOR] Nenhum token coletado de nenhuma exchange." }
            return
        }

        // 2. Funde por símbolo (múltiplas exchanges para o mesmo token = candidatos mais ricos)
        //    Para o ranking de prioridade, mantém o maior quoteVolume como referência
        val excludeUpper = props.excludeSymbols.map { it.uppercase() }.toSet()
        val topBySymbol = allTokens
            .groupBy { it.symbol.uppercase() }
            .filterKeys { it !in excludeUpper }
            .mapValues { (_, tokens) -> tokens.maxByOrNull { it.quoteVolume24h }!! }
            .values
            .sortedByDescending { it.quoteVolume24h }
            .take(props.topN)

        // 3. Filtra tokens já configurados (habilitados ou não)
        val existingSymbols = pairConfigProvider.allConfiguredPairs()
            .map { it.baseToken.symbol.uppercase() }
            .toSet()

        val newTokens = topBySymbol.filter { it.symbol.uppercase() !in existingSymbols }

        if (newTokens.isEmpty()) {
            log.info { "[CAÇADOR] Nenhum token novo identificado. Todos os top ${props.topN} já estão configurados." }
            return
        }

        log.info { "[CAÇADOR] ${newTokens.size} token(s) candidato(s) ao onboarding: ${newTokens.map { "${it.symbol}(vol=\$${it.quoteVolume24h.toLong()})" }}" }

        // 4. Onboarding best-effort: falhas individuais não interrompem os demais
        var sucessos = 0
        var falhas = 0
        for (token in newTokens) {
            try {
                val command = OnboardPairCommand(symbol = token.symbol, autoEnabled = true)
                val pair = onboardUseCase.execute(command)
                log.info { "[CAÇADOR] Token ${token.symbol} onboarded — pair=${pair.id} cex=${pair.cexCandidates.map { it.exchangeId }}" }
                sucessos++
            } catch (e: Exception) {
                log.warn { "[CAÇADOR] Skipping ${token.symbol}: ${e.message}" }
                falhas++
            }
        }

        log.info { "[CAÇADOR] Varredura concluída — onboarded=$sucessos skip/falha=$falhas" }
    }
}
