package com.uniswap.lab.core.config

import com.configcat.ConfigCatClient
import com.configcat.PollingModes
import com.configcat.OverrideBehaviour
import com.configcat.OverrideDataSourceBuilder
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
    @Value("\${arbitrage.configcat.sdk-key}") private val sdkKey: String,
    @Value("\${arbitrage.configcat.flags.execution_enabled:false}") private val executionEnabled: Boolean,
    @Value("\${arbitrage.configcat.flags.spot_enabled:false}") private val spotEnabled: Boolean,
    @Value("\${arbitrage.configcat.flags.perp_enabled:false}") private val perpEnabled: Boolean,
) {

    companion object {
        private const val POLL_INTERVAL_SECONDS = 30
    }

    @Bean(destroyMethod = "close")
    fun configCatClient(): ConfigCatClient {
        if (sdkKey.isBlank()) {
            log.warn { "[ConfigCat] CONFIGCAT_SDK_KEY ausente — flags carregadas do application-arbitrage.yml (modo offline local)." }
            if (!executionEnabled) {
                log.warn { "╔══════════════════════════════════════════════════════════════════════╗" }
                log.warn { "║                    *** SHADOW MODE ATIVADO ***                       ║" }
                log.warn { "╠══════════════════════════════════════════════════════════════════════╣" }
                log.warn { "║  Toggle execution_enabled=false — nenhuma ordem real será enviada.   ║" }
                log.warn { "╠══════════════════════════════════════════════════════════════════════╣" }
                log.warn { "║  Flags carregadas do application-arbitrage.yml:                      ║" }
                log.warn { "║    execution_enabled : false  ← execução bloqueada (shadow mode)    ║" }
                log.warn { "║    spot_enabled      : $spotEnabled${if (spotEnabled) "  ← perna SPOT ativa (simulada)" else "  ← perna SPOT bloqueada"}".padEnd(70) + "║" }
                log.warn { "║    perp_enabled      : $perpEnabled${if (perpEnabled) "  ← perna PERP ativa (simulada)" else "  ← perna PERP bloqueada"}".padEnd(70) + "║" }
                log.warn { "╠══════════════════════════════════════════════════════════════════════╣" }
                log.warn { "║  Para habilitar execução real:                                       ║" }
                log.warn { "║    1. Defina execution_enabled=true no application-arbitrage.yml    ║" }
                log.warn { "║    2. Ou configure CONFIGCAT_SDK_KEY e ative no dashboard remoto    ║" }
                log.warn { "║    3. Reinicie o bot                                                  ║" }
                log.warn { "╚══════════════════════════════════════════════════════════════════════╝" }
            } else {
                log.info { "[ConfigCat] execution_enabled=true em modo offline — flags: spot=$spotEnabled, perp=$perpEnabled." }
            }
            return ConfigCatClient.get("local-offline-placeholder") { options ->
                // Sem SDK Key: modo local com todas as flags habilitadas.
                // Em produção, configure CONFIGCAT_SDK_KEY para controle remoto real.
                options.flagOverrides(
                    OverrideDataSourceBuilder.map(
                        mapOf(
                            "execution_enabled" to executionEnabled,
                            "spot_enabled"      to spotEnabled,
                            "perp_enabled"      to perpEnabled,
                        )
                    ),
                    OverrideBehaviour.LOCAL_ONLY,
                )
            }
        }
        log.info {
            "[ConfigCat] Inicializando cliente AutoPoll " +
            "(poll=${POLL_INTERVAL_SECONDS}s, sdk-key=${sdkKey.take(8)}...)"
        }
        return ConfigCatClient.get(sdkKey) { options ->
            options.pollingMode(PollingModes.autoPoll(POLL_INTERVAL_SECONDS))
        }
    }
}
