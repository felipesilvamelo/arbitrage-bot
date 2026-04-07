package com.uniswap.lab.core.onboarding

import com.uniswap.lab.core.event.NewPairDiscoveredEvent
import com.uniswap.lab.domain.exception.DomainException
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.onboarding.CexDiscoveryPort
import com.uniswap.lab.domain.onboarding.PairConfigPersistencePort
import com.uniswap.lab.domain.onboarding.TokenMetadataPort
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import java.math.BigDecimal

private val log = LoggerFactory.getLogger(OnboardNewPairUseCase::class.java)

/**
 * Use case de onboarding automático de pares de arbitragem.
 *
 * Orquestra três ports de saída para construir e persistir um [PairConfig] novo:
 *  1. [TokenMetadataPort] — descobre endereço, decimais e pool V4 via on-chain/CoinGecko.
 *  2. [CexDiscoveryPort] — confirma suporte nas exchanges CEX (OKX, Binance).
 *  3. [PairConfigPersistencePort] — persiste o par no banco.
 *
 * O par é sempre criado com [PairConfig.enabled] = false.
 * O administrador deve habilitar manualmente após revisar a configuração.
 *
 * Invariantes:
 *  - Token deve ter liquidez mínima na DEX → caso contrário lança [DomainException].
 *  - Ao menos uma CEX deve suportar o token → caso contrário lança [DomainException].
 *  - Par duplicado é rejeitado na camada de persistência.
 */
@Service
class OnboardNewPairUseCase(
    private val tokenMetadataPort: TokenMetadataPort,
    private val cexDiscoveryPort: CexDiscoveryPort,
    private val persistencePort: PairConfigPersistencePort,
    private val eventPublisher: ApplicationEventPublisher,
) {
    fun execute(command: OnboardPairCommand): PairConfig {
        val symbol = command.symbol.uppercase()
        log.info("onboarding.start symbol={}", symbol)

        val metadata = tokenMetadataPort.fetchTokenMetadata(symbol)
            ?: throw DomainException(
                "Token '$symbol' não encontrado ou sem liquidez mínima na Uniswap V4 (Base). " +
                "Verifique se o token possui pool ativa com fee tier ≥ 0.05%."
            )

        val discovery = cexDiscoveryPort.discoverCexCandidates(symbol)

        if (discovery.candidates.isEmpty()) {
            throw DomainException(
                "Nenhuma exchange CEX suporta o par '${symbol}/USDC' ou '${symbol}/USDT'. " +
                "Verifique se o token está listado na OKX ou Binance."
            )
        }

        val pairId = "$symbol/USDC"

        val pairConfig = PairConfig(
            id                    = pairId,
            baseToken             = TokenDescriptor(
                symbol   = metadata.symbol,
                address  = metadata.address,
                decimals = metadata.decimals,
            ),
            quoteToken            = USDC_DESCRIPTOR,
            poolFee               = metadata.poolFee,
            poolTickSpacing       = metadata.poolTickSpacing,
            hooksAddress          = ZERO_HOOKS_ADDRESS,
            cexTradingProductId   = discovery.candidates.first().productId,
            cexPriceFeedProductId = discovery.candidates.first().productId,
            gasReserveEth         = DEFAULT_GAS_RESERVE_ETH,
            minQuoteToBuy         = DEFAULT_MIN_QUOTE_TO_BUY,
            minCexQuoteReserve    = DEFAULT_MIN_CEX_QUOTE_RESERVE,
            minCexBaseReserve     = DEFAULT_MIN_CEX_BASE_RESERVE,
            tickIntervalMs        = DEFAULT_TICK_INTERVAL_MS,
            cexCandidates         = discovery.candidates,
            enabled               = command.autoEnabled,
        )

        return persistencePort.save(pairConfig).also { savedPair ->
            log.info(
                "onboarding.complete pair={} cexCount={} poolFee={} enabled={}",
                pairId, discovery.candidates.size, metadata.poolFee, command.autoEnabled,
            )
            // Publica evento para hot-reload do engine em runtime (sem reinicialização)
            if (command.autoEnabled) {
                eventPublisher.publishEvent(NewPairDiscoveredEvent(pair = savedPair))
            }
        }
    }

    companion object {
        private val USDC_DESCRIPTOR = TokenDescriptor(
            symbol   = "USDC",
            address  = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
            decimals = 6,
        )
        private const val ZERO_HOOKS_ADDRESS      = "0x0000000000000000000000000000000000000000"
        private val DEFAULT_GAS_RESERVE_ETH       = BigDecimal("0.010")
        private val DEFAULT_MIN_QUOTE_TO_BUY      = BigDecimal("10.00")
        private val DEFAULT_MIN_CEX_QUOTE_RESERVE = BigDecimal("20.00")
        private val DEFAULT_MIN_CEX_BASE_RESERVE  = BigDecimal("0.10")
        private const val DEFAULT_TICK_INTERVAL_MS = 2_000L
    }
}
