package com.uniswap.lab.persistence.pair

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.uniswap.lab.domain.models.CexConversionFallback
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.PairRebalanceConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant

@Entity
@Table(name = "pair_configs")
class PairConfigJpaEntity(

    @Id
    val id: String,

    val enabled: Boolean,

    // Base token
    val baseSymbol:   String,
    val baseAddress:  String,
    val baseDecimals: Int,

    // Quote token
    val quoteSymbol:   String,
    val quoteAddress:  String,
    val quoteDecimals: Int,

    // Uniswap V4 pool
    val poolFee:       Int,
    val poolTickSpacing: Int,
    val hooksAddress:  String,

    // CEX
    val cexTradingProductId:   String,
    val cexPriceFeedProductId: String,
    val cexBaseDecimals:       Int,

    // Limites operacionais
    @Column(precision = 18, scale = 8) val gasReserveEth:       BigDecimal,
    @Column(precision = 18, scale = 4) val minQuoteToBuy:       BigDecimal,
    @Column(precision = 18, scale = 4) val minCexQuoteReserve:  BigDecimal,
    @Column(precision = 18, scale = 8) val minCexBaseReserve:   BigDecimal,

    // Trade
    val tickIntervalMs: Long,
    @Column(precision = 18, scale = 4) val tradeSizeUsd:        BigDecimal?,
    @Column(precision = 18, scale = 4) val minNetProfitUsd:     BigDecimal?,
    @Column(precision = 10, scale = 6) val priceImpactEstPct:   BigDecimal,
    @Column(precision = 10, scale = 4) val minProfitCostRatio:  BigDecimal?,

    // Rebalance (null = desabilitado)
    @Column(precision = 5, scale = 4) val rebalanceTargetBasePct: BigDecimal?,
    @Column(precision = 5, scale = 4) val rebalanceThresholdPct:  BigDecimal?,

    // Conversão oportunista CEX
    val opportunisticConversionEnabled: Boolean = false,

    @Column(columnDefinition = "text")
    val cexFallbackConversionTokensJson: String = "[]",

    val updatedAt: Instant,
) {
    fun toDomain(): PairConfig = PairConfig(
        id         = id,
        baseToken  = TokenDescriptor(baseSymbol,  baseAddress,  baseDecimals),
        quoteToken = TokenDescriptor(quoteSymbol, quoteAddress, quoteDecimals),
        poolFee         = poolFee,
        poolTickSpacing = poolTickSpacing,
        hooksAddress    = hooksAddress,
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
        enabled                = enabled,
        rebalance              = if (rebalanceTargetBasePct != null && rebalanceThresholdPct != null)
            PairRebalanceConfig(
                targetBasePct  = rebalanceTargetBasePct.toDouble(),
                thresholdPct   = rebalanceThresholdPct.toDouble(),
            ) else null,
        opportunisticConversionEnabled = opportunisticConversionEnabled,
        cexFallbackConversionTokens    = try {
            jacksonObjectMapper().readValue(cexFallbackConversionTokensJson)
        } catch (e: Exception) { emptyList() },
    )
}
