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
)
