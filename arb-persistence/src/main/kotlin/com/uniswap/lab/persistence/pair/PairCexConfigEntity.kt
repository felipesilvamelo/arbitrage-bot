package com.uniswap.lab.persistence.pair

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * Entidade JPA para `pair_cex_configs`.
 *
 * Representa uma exchange CEX candidata para um par de arbitragem.
 * Todas as exchanges são candidatas iguais — sem hierarquia primária/secundária.
 * Um par pode ter N entradas nesta tabela (uma por exchange configurada).
 *
 * Chave primária composta (pair_id, exchange_id) garante unicidade:
 * um par não pode ter duas entradas para a mesma exchange.
 */
@Entity
@Table(name = "pair_cex_configs")
class PairCexConfigEntity(

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "pair_id", nullable = false)
    val pairId: String,

    /** Identificador da exchange (ex: "OKX", "BINANCE"). */
    @Column(name = "exchange_id", nullable = false)
    val exchangeId: String,

    /** Product ID nesta exchange (ex: "ETH-USDT", "ETHUSDT", "LINK-USDT-SWAP"). */
    @Column(name = "product_id", nullable = false)
    val productId: String,

    /**
     * Modelo de execução: "SPOT" (default) ou "PERP".
     * Mapeado para [CexTradeType] em [PairConfigJpaEntity.toDomain].
     */
    @Column(name = "trade_type", nullable = false)
    val tradeType: String = "SPOT",

    /**
     * Funding rate adverso máximo tolerado por período de 8h (valor absoluto).
     * Ex: 0.001 = 0.10% → se |fundingRate| > este valor E direção adversa,
     * o ArbEngine rejeita o trade PERP com SKIP[TOXIC_FUNDING_RATE].
     * Default: 0.001 (alinhado com o default da migration V14).
     */
    @Column(name = "max_funding_rate_pct", nullable = false, precision = 10, scale = 6)
    val maxFundingRatePct: java.math.BigDecimal = java.math.BigDecimal("0.001"),

    /**
     * Alavancagem cross margin aplicada a este par na CEX.
     *
     * Para PERP, valores > 1 reduzem o requisito de margem local para
     * (notional / leverage), liberando capital para o lado DEX.
     * Default 1 mantém comportamento pré-V33 (bot assume 1x).
     *
     * Propagado para a exchange por [CexLeverageEnforcerCheck] no startup
     * via `setLeverage(productId, leverage)`.
     */
    @Column(name = "leverage", nullable = false)
    val leverage: Int = 1,
)
