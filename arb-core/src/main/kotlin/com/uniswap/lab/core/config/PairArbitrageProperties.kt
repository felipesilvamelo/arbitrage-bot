package com.uniswap.lab.core.config

import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.PairRebalanceConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Propriedades de configuração para pares de arbitragem alternativos (altcoins).
 *
 * Lidas do YAML sob `arbitrage.multi-pair.pairs`.
 * Cada entrada com `enabled: true` gera um [ArbEngine] ativo via
 * [com.uniswap.lab.app.config.PairEngineConfig].
 *
 * Cada par configurado aqui gera um [ArbEngine] dedicado no startup via [com.uniswap.lab.app.config.PairEngineConfig].
 *
 * Exemplo YAML:
 * ```yaml
 * arbitrage:
 *   multi-pair:
 *     pairs:
 *       - id: "LINK/USDC"
 *         enabled: false          # toggle — true para ativar
 *         base-token:
 *           symbol: "LINK"
 *           address: "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e19"
 *           decimals: 18
 *         ...
 * ```
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.multi-pair")
class PairArbitrageProperties {

    /** Lista de pares alternativos configurados. Vazia por padrão (sem altcoins). */
    var pairs: List<PairProperties> = emptyList()

    /** Converte as propriedades do par para o modelo de domínio [PairConfig]. */
    fun activePairs(): List<PairConfig> =
        pairs.filter { it.enabled }.map { it.toDomain() }

    /** Todos os pares (incluindo desativados) — para aprovações no startup. */
    fun allConfiguredPairs(): List<PairConfig> = pairs.map { it.toDomain() }

    // ─── Propriedades do par ─────────────────────────────────────────────────

    data class PairProperties(
        /** Identificador único do par (ex: "LINK/USDC"). */
        var id: String = "",

        /**
         * Toggle de ativação.
         * false (padrão) = engine não criado, zero overhead de CPU/memória/RPC.
         * true           = engine ativo, disputa slots de execução com o par ETH.
         */
        var enabled: Boolean = false,

        /** Token base (o que o bot compra/vende no DEX). */
        var baseToken: TokenProperties = TokenProperties(),

        /** Token cotação DEX — USDC on-chain (Base). CEX opera com USDT via cexTradingProductId. */
        var quoteToken: TokenProperties = TokenProperties(
            symbol  = "USDC",
            address = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
            decimals = 6,
        ),

        // ── Pool Uniswap V4 ──────────────────────────────────────────────────

        /** Fee tier da pool em bps × 100 (500 = 0.05%, 3000 = 0.3%, 10000 = 1%). */
        var poolFee: Int = 3000,

        /** Tick spacing da pool (10 para 0.05%, 60 para 0.3%, 200 para 1%). */
        var poolTickSpacing: Int = 60,

        /** Endereço dos hooks (zero address = sem hooks). */
        var hooksAddress: String = "0x0000000000000000000000000000000000000000",

        // ── CEX ──────────────────────────────────────────────────────────────

        /**
         * Produto da OKX Spot API para COLOCAÇÃO DE ORDENS.
         * OKX não tem pares USDC — usar USDT.
         * Ex: "LINK-USDT", "ETH-USDT"
         */
        var cexTradingProductId: String = "",

        /**
         * Produto do WebSocket OKX para LEITURA DE PREÇO.
         * Usar USDT — mesmos instrumentos da trading API.
         * Ex: "LINK-USDT", "ETH-USDT"
         */
        var cexPriceFeedProductId: String = "",

        // ── Limites operacionais ─────────────────────────────────────────────

        /**
         * ETH mínimo a manter para cobrir gás de qualquer trade.
         * Aplica-se a todos os pares — gás é sempre ETH na Base.
         */
        var gasReserveEth: BigDecimal = BigDecimal("0.010"),

        /** USDC mínimo na carteira DEX para disparar DEX_BUY. */
        var minQuoteToBuy: BigDecimal = BigDecimal("20.00"),

        /** USDT mínimo a manter na OKX após cada trade. */
        var minCexQuoteReserve: BigDecimal = BigDecimal("20.00"),

        /** Quantidade mínima do token base a manter na Coinbase. */
        var minCexBaseReserve: BigDecimal = BigDecimal.ZERO,

        /** Intervalo de avaliação em ms. Recomendado: 2000 para altcoins. */
        var tickIntervalMs: Long = 2_000L,

        /**
         * Tamanho fixo de trade em USD (ex: 100.00).
         * null (padrão) = usa tradeSizeFactor do perfil × saldo disponível.
         * Deve ser ≥ minQuoteToBuy — validado no startup.
         */
        var tradeSizeUsd: BigDecimal? = null,

        /**
         * Casas decimais aceitas pela OKX para o base token (lot size).
         * Ex: LINK/UNI = 2, BTC = 6. Padrão: 2.
         */
        var cexBaseDecimals: Int = 2,

        /**
         * Fração-alvo do portfólio CEX no token base (0.50 = 50%).
         * null (padrão) = rebalance automático desabilitado para este par.
         */
        var rebalanceTargetBasePct: Double? = null,

        /**
         * Desvio máximo tolerado antes de rebalancear (0.15 = 15pp).
         * Ignorado se rebalanceTargetBasePct for null.
         */
        var rebalanceThresholdPct: Double = 0.15,

        /**
         * Lucro líquido mínimo por trade em USD para este par.
         * null (padrão) = usa o valor do perfil global.
         */
        var minNetProfitUsd: BigDecimal? = null,

        /**
         * Estimativa de impacto de preço usada no filtro de P&L.
         * Pools com baixa liquidez exigem valor maior (ex: 0.0035 = 0.35%).
         * Padrão: 0.0005 (0.05%) — adequado para pools profundas.
         */
        var priceImpactEstPct: BigDecimal = BigDecimal("0.0005"),

        /**
         * Slippage máximo (bps) tolerado no book da CEX ao dimensionar o trade.
         * Padrão 10 bps — pares com spread mais amplo (altcoins) devem aumentar
         * para evitar rejeições `NO_LIQUIDITY` em oportunidades reais.
         */
        var maxBookSlippageBps: Int = 10,

        /**
         * Override por par do guard dinâmico de funding fees acumuladas (% do nocional).
         * null (padrão) = usa o valor global `arbitrage.exit.perp-funding-guard-pct`.
         */
        var perpFundingGuardPct: BigDecimal? = null,

        /**
         * Fração máxima da liquidez do book (dentro de [maxBookSlippageBps]) que um
         * trade pode consumir antes de ser bloqueado como `SELF_ARB_RISK`. Default 0.9.
         */
        var selfArbBookDepthRatio: BigDecimal = BigDecimal("0.9"),
    ) {
        /** Converte para o modelo de domínio imutável [PairConfig]. */
        fun toDomain(): PairConfig = PairConfig(
            id                   = id,
            baseToken            = baseToken.toDomain(),
            quoteToken           = quoteToken.toDomain(),
            poolFee              = poolFee,
            poolTickSpacing      = poolTickSpacing,
            hooksAddress         = hooksAddress,
            cexTradingProductId  = cexTradingProductId,
            cexPriceFeedProductId = cexPriceFeedProductId,
            gasReserveEth        = gasReserveEth,
            minQuoteToBuy        = minQuoteToBuy,
            minCexQuoteReserve   = minCexQuoteReserve,
            minCexBaseReserve    = minCexBaseReserve,
            tickIntervalMs       = tickIntervalMs,
            tradeSizeUsd         = tradeSizeUsd,
            cexBaseDecimals      = cexBaseDecimals,
            enabled              = enabled,
            rebalance            = rebalanceTargetBasePct?.let {
                PairRebalanceConfig(targetBasePct = it, thresholdPct = rebalanceThresholdPct)
            },
            minNetProfitUsd       = minNetProfitUsd,
            priceImpactEstPct     = priceImpactEstPct,
            maxBookSlippageBps    = maxBookSlippageBps,
            perpFundingGuardPct   = perpFundingGuardPct,
            selfArbBookDepthRatio = selfArbBookDepthRatio,
        )
    }

    data class TokenProperties(
        var symbol:   String = "",
        var address:  String = "",
        var decimals: Int    = 18,
    ) {
        fun toDomain() = TokenDescriptor(symbol = symbol, address = address, decimals = decimals)
    }
}
