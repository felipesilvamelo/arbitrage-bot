package com.uniswap.lab.persistence.pair

import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.onboarding.PairConfigPersistencePort
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * Adapter JPA para o port [PairConfigPersistencePort].
 *
 * Converte o domain object [PairConfig] para a entidade JPA [PairConfigJpaEntity],
 * persiste via [PairConfigJpaRepository] e converte de volta para o domínio.
 *
 * Registrado como bean Spring — injetado no [com.uniswap.lab.core.onboarding.OnboardNewPairUseCase]
 * via port interface, sem acoplamento direto à implementação JPA.
 */
@Component
class PairConfigPersistenceAdapter(
    private val repository: PairConfigJpaRepository,
) : PairConfigPersistencePort {

    override fun save(pair: PairConfig): PairConfig =
        repository.save(pair.toJpaEntity()).toDomain()

    override fun existsById(id: String): Boolean =
        repository.existsById(id)

    private fun PairConfig.toJpaEntity(): PairConfigJpaEntity {
        val cexEntities = cexCandidates.map { cfg ->
            PairCexConfigEntity(
                pairId           = id,
                exchangeId       = cfg.exchangeId,
                productId        = cfg.productId,
                tradeType        = cfg.tradeType.name,
                maxFundingRatePct = cfg.maxFundingRatePct,
                leverage         = cfg.leverage,
            )
        }.toMutableList()

        return PairConfigJpaEntity(
            id                     = id,
            enabled                = enabled,
            baseSymbol             = baseToken.symbol,
            baseAddress            = baseToken.address,
            baseDecimals           = baseToken.decimals,
            quoteSymbol            = quoteToken.symbol,
            quoteAddress           = quoteToken.address,
            quoteDecimals          = quoteToken.decimals,
            poolFee                = poolFee,
            poolTickSpacing        = poolTickSpacing,
            hooksAddress           = hooksAddress,
            cexTradingProductId    = cexTradingProductId,
            cexPriceFeedProductId  = cexPriceFeedProductId,
            cexBaseDecimals        = cexBaseDecimals,
            gasReserveEth          = gasReserveEth,
            minQuoteToBuy          = minQuoteToBuy,
            minCexQuoteReserve     = minCexQuoteReserve,
            minCexBaseReserve      = minCexBaseReserve,
            tickIntervalMs         = tickIntervalMs,
            tradeSizeUsd           = tradeSizeUsd,
            minNetProfitUsd        = minNetProfitUsd,
            priceImpactEstPct      = priceImpactEstPct,
            minProfitCostRatio     = minProfitCostRatio,
            rebalanceTargetBasePct = rebalance?.targetBasePct?.toBigDecimal(),
            rebalanceThresholdPct  = rebalance?.thresholdPct?.toBigDecimal(),
            selfArbThresholdPct    = selfArbThresholdPct,
            cexBalanceBufferPct    = cexBalanceBufferPct,
            multiFeeEnabled        = multiFeeEnabled,
            dexProtocol            = dexProtocol.name,
            updatedAt              = Instant.now(),
            cexConfigs             = cexEntities,
        )
    }
}
