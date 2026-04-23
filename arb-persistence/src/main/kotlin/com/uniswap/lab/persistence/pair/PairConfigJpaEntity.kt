package com.uniswap.lab.persistence.pair

import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.PairRebalanceConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.OneToMany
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
    @Column(precision = 10, scale = 6) val priceImpactEstPct:   BigDecimal?,
    @Column(precision = 10, scale = 4) val minProfitCostRatio:  BigDecimal?,

    // Rebalance (null = desabilitado)
    @Column(precision = 5, scale = 4) val rebalanceTargetBasePct: BigDecimal?,
    @Column(precision = 5, scale = 4) val rebalanceThresholdPct:  BigDecimal?,

    // Self-arb / CEX buffer (null = usa defaults do engine)
    @Column(precision = 10, scale = 6) val selfArbThresholdPct: BigDecimal? = null,
    @Column(precision = 10, scale = 6) val cexBalanceBufferPct: BigDecimal? = null,

    // Smart Order Routing — DEX
    val multiFeeEnabled: Boolean = false,

    /**
     * Protocolo DEX desta pool.
     * Padrão "UNISWAP_V4" — retrocompatibilidade com todos os pares existentes (migration V23).
     */
    val dexProtocol: String = DexProtocol.UNISWAP_V4.name,

    // Legado: mantido para rollback (substituído por pair_cex_configs como fonte de verdade).
    // Será removido em migration futura após estabilização.
    val cexSecondaryExchange: String? = null,
    val cexSecondaryProductId: String? = null,

    val updatedAt: Instant,

    /**
     * Exchanges CEX candidatas para este par (tabela pair_cex_configs).
     * Substitui os campos legados cexTradingProductId (OKX implícito) e
     * cexSecondaryExchange/cexSecondaryProductId. Todas as exchanges são iguais.
     */
    @OneToMany(
        fetch   = FetchType.EAGER,
        cascade = [CascadeType.ALL],
        orphanRemoval = true,
    )
    @jakarta.persistence.JoinColumn(name = "pair_id")
    val cexConfigs: MutableList<PairCexConfigEntity> = mutableListOf(),
) {
    fun toDomain(): PairConfig {
        // Constrói a lista de candidatos CEX a partir de pair_cex_configs.
        // Quando a tabela está vazia (pares criados antes da V11), mantém o comportamento
        // legado usando cexTradingProductId como único candidato OKX.
        val candidates = if (cexConfigs.isNotEmpty()) {
            cexConfigs.map {
                CexExchangeConfig(
                    exchangeId        = it.exchangeId,
                    productId         = it.productId,
                    tradeType         = runCatching { CexTradeType.valueOf(it.tradeType) }.getOrDefault(CexTradeType.SPOT),
                    maxFundingRatePct = it.maxFundingRatePct,
                    leverage          = it.leverage,
                )
            }
        } else {
            listOf(CexExchangeConfig("OKX", cexTradingProductId))
        }

        return PairConfig(
            id         = id,
            baseToken  = TokenDescriptor(baseSymbol,  baseAddress,  baseDecimals),
            quoteToken = TokenDescriptor(quoteSymbol, quoteAddress, quoteDecimals),
            poolFee         = poolFee,
            poolTickSpacing = poolTickSpacing,
            hooksAddress    = hooksAddress,
            // cexTradingProductId: derivado do primeiro candidato (atualizado pelo SOR em runtime).
            cexTradingProductId    = candidates.first().productId,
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
            selfArbThresholdPct    = selfArbThresholdPct,
            cexBalanceBufferPct    = cexBalanceBufferPct,
            multiFeeEnabled        = multiFeeEnabled,
            dexProtocol            = runCatching { DexProtocol.valueOf(dexProtocol) }
                                         .getOrDefault(DexProtocol.UNISWAP_V4),
            cexCandidates          = candidates,
        )
    }
}
