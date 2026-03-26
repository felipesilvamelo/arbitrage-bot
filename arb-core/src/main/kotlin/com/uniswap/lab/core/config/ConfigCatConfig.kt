package com.uniswap.lab.core.config

import com.configcat.ConfigCatClient
import com.configcat.PollingModes
import mu.KotlinLogging
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

private val log = KotlinLogging.logger {}

/**
 * Instancia o [ConfigCatClient] em modo AutoPoll.
 *
 * O download das regras ocorre em background a cada [POLL_INTERVAL_SECONDS].
 * A avaliação de cada flag no hot-path é feita exclusivamente na memória RAM
 * local (O(1), zero I/O de rede).
 *
 * Flags esperadas no dashboard ConfigCat:
 *   - execution_enabled  → habilita execução real de ordens (Shadow Mode quando false)
 *   - spot_enabled        → habilita perna SPOT
 *   - perp_enabled        → habilita perna PERP
 *
 * Fail-safe: todos os defaults são `false` — se a CDN cair ou a chave for
 * inválida, o bot para de executar silenciosamente até a conectividade ser
 * restaurada.
 */
@Configuration
class ConfigCatConfig(
    @Value("\${arbitrage.configcat.sdk-key}") private val sdkKey: String
) {

    companion object {
        private const val POLL_INTERVAL_SECONDS = 30
    }

    @Bean(destroyMethod = "close")
    fun configCatClient(): ConfigCatClient {
        log.info {
            "[ConfigCat] Inicializando cliente AutoPoll " +
            "(poll=${POLL_INTERVAL_SECONDS}s, sdk-key=${sdkKey.take(8)}...)"
        }
        return ConfigCatClient.get(sdkKey) { options ->
            options.pollingMode(PollingModes.autoPoll(POLL_INTERVAL_SECONDS))
        }
    }
}
