package com.uniswap.lab.domain.models

import java.math.BigDecimal

/**
 * Configuração imutável de um par de arbitragem (ex: ETH/USDC, LINK/USDC, cbETH/USDC).
 *
 * Centraliza todos os parâmetros necessários para operar um par específico:
 *  - Tokens (endereços, decimais, símbolo)
 *  - Pool Uniswap V4 (fee, tickSpacing, hooksAddress)
 *  - CEX (produto de trading e de price feed)
 *  - Limites operacionais (reservas mínimas, tamanho mínimo)
 *  - Scheduling (intervalo do tick)
 *
 * Propriedades derivadas:
 *  - [baseIsToken0]: determina a ordenação de tokens na pool (address sort)
 *  - [computeZeroForOne]: calcula a direção do swap para cada [TradeDirection]
 *  - [baseIsNativeEth]: identifica se o token base é ETH nativo (0x000...000)
 */
data class PairConfig(
    /** Identificador legível do par (ex: "ETH/USDC", "LINK/USDC"). */
    val id: String,

    /** Token base — o ativo que o bot compra/vende. */
    val baseToken: TokenDescriptor,

    /** Token cotação — sempre USDC neste bot. */
    val quoteToken: TokenDescriptor,

    // ── Pool Uniswap V4 ───────────────────────────────────────────────────────

    /** Fee tier da pool (ex: 500 = 0.05%, 3000 = 0.3%, 10000 = 1%). */
    val poolFee: Int,

    /** Espaçamento de ticks da pool (ex: 10 para 0.05%, 60 para 0.3%). */
    val poolTickSpacing: Int,

    /** Endereço dos hooks (zero address = sem hooks). */
    val hooksAddress: String = "0x0000000000000000000000000000000000000000",

    // ── CEX (Coinbase Advanced Trade) ─────────────────────────────────────────

    /**
     * Produto usado para COLOCAR ORDENS na Advanced Trade API.
     * Ex: "ETH-USDC", "LINK-USDC", "CBETH-USDC"
     */
    val cexTradingProductId: String,

    /**
     * Produto assinado no WebSocket do exchange para LEITURA DE PREÇO.
     * Ex: "ETH-USD", "LINK-USD", "CBETH-USD"
     * (o WebSocket público não tem pares USDC — usa USD como proxy)
     */
    val cexPriceFeedProductId: String,

    // ── Limites operacionais ──────────────────────────────────────────────────

    /**
     * ETH mínimo a manter na carteira DEX para cobrir gas de qualquer operação.
     * Aplica-se a todos os pares, pois gas é sempre pago em ETH nativo na Base.
     */
    val gasReserveEth: BigDecimal,

    /** Valor mínimo em USDC (quote) na carteira DEX para disparar DEX_BUY. */
    val minQuoteToBuy: BigDecimal,

    /** USDC mínimo a manter na Coinbase após cada trade (buffer de reserva CEX). */
    val minCexQuoteReserve: BigDecimal,

    /** Quantidade mínima do token base a manter na Coinbase (buffer de reserva CEX). */
    val minCexBaseReserve: BigDecimal,

    // ── Scheduling ────────────────────────────────────────────────────────────

    /** Intervalo entre avaliações em ms. ETH usa 500; altcoins recomendado: 2000. */
    val tickIntervalMs: Long,

    /**
     * Tamanho fixo de trade em USD por avaliação (ex: 100.00).
     *
     * null (padrão) = usa [com.uniswap.lab.core.config.ArbitrageDefaults.tradeSizeFactor]
     *                 × saldo disponível — comportamento original.
     * Quando definido, o engine usa exatamente este valor por trade:
     *   DEX_SELL: converte USD → unidades do token base pelo preço CEX, limitado ao saldo usável.
     *   DEX_BUY:  usa este valor diretamente como USDC a gastar, limitado ao saldo disponível.
     *
     * Deve ser ≥ [minQuoteToBuy] — validado no startup pelo PairEngineConfig.
     */
    val tradeSizeUsd: BigDecimal? = null,

    /**
     * Precisão decimal aceita pela Coinbase para o base token neste par.
     *
     * Coinbase rejeita ordens com mais casas decimais do que o `base_increment`
     * do produto (erro PREVIEW_INVALID_SIZE_PRECISION).
     * Exemplos: AERO/UNI/MORPHO = 2, cbBTC = 6.
     * Padrão conservador: 2.
     */
    val cexBaseDecimals: Int = 2,

    /**
     * Toggle de ativação do par.
     * false = engine não é criado, zero overhead.
     * true  = engine ativo e disputando slots de execução.
     */
    val enabled: Boolean = false,

    /** null = rebalance automático CEX desabilitado para este par. */
    val rebalance: PairRebalanceConfig? = null,

    /**
     * Lucro líquido mínimo por trade em USD, específico para este par.
     * null (padrão) = usa o valor do perfil global (CONSERVATIVE/MODERATE/AGGRESSIVE).
     * Útil para pares com trade size pequeno onde o min-profit do perfil cria um
     * floor de spread inatingível (ex: $0.02 com trade de $20 → floor ~0.71%).
     */
    val minNetProfitUsd: BigDecimal? = null,

    /**
     * Estimativa de impacto de preço para o filtro de P&L (ex: 0.0005 = 0.05%).
     * Pools com baixa liquidez exigem um valor maior (ex: 0.0035 = 0.35%).
     * Padrão: 0.0005 (5 bps) — adequado para pools profundas (ETH, cbBTC).
     */
    val priceImpactEstPct: BigDecimal = BigDecimal("0.0005"),

    /**
     * Multiplicador mínimo de lucro sobre custo total (gas + fees).
     * Lucro bruto deve ser >= minProfitCostRatio × custo total.
     * null (padrão) = filtro desabilitado; usa apenas minNetProfitUsd absoluto.
     */
    val minProfitCostRatio: BigDecimal? = null,

    /**
     * Habilita conversão oportunista no CEX quando o saldo está insuficiente.
     *
     * Quando true, ao invés de descartar a oportunidade por falta de saldo CEX,
     * o engine tenta converter apenas o shortfall (market order no CEX) antes de
     * executar o arb — desde que o lucro líquido pós-conversão ainda supere
     * [minNetProfitUsd]. Recomendado para altcoins com spread > 0.5%.
     *
     * false (padrão) = comportamento original (skip imediato).
     */
    val opportunisticConversionEnabled: Boolean = false,

    /**
     * Tokens alternativos no CEX que podem ser vendidos para USDT quando o token
     * base do par está insuficiente para conversão oportunista.
     * Iterados em ordem; o primeiro viável (saldo + lucratividade) é usado.
     * Requer [opportunisticConversionEnabled] = true.
     */
    val cexFallbackConversionTokens: List<CexConversionFallback> = emptyList(),
) {
    // ── Propriedades derivadas ────────────────────────────────────────────────

    /**
     * true quando o endereço do baseToken é lexicograficamente menor que o quoteToken.
     * Determina qual é currency0/currency1 na pool Uniswap V4.
     *
     * Uniswap V4 ordena os tokens por endereço (ascending).
     * Ex: WETH(0x000) < USDC(0x833) → WETH é currency0, USDC é currency1.
     * Ex: USDC(0x833) < LINK(0x88F) → USDC é currency0, LINK é currency1.
     */
    val baseIsToken0: Boolean get() =
        baseToken.address.lowercase() < quoteToken.address.lowercase()

    /**
     * Calcula zeroForOne para o swap dado a direção e a ordenação de tokens deste par.
     *
     * zeroForOne=true  → vender token0, comprar token1
     * zeroForOne=false → vender token1, comprar token0
     *
     * DEX_SELL (vender base):
     *   - Se base=token0: zeroForOne=true
     *   - Se base=token1: zeroForOne=false
     * DEX_BUY (comprar base, vender quote):
     *   - Se base=token0: vender token1(quote) → zeroForOne=false
     *   - Se base=token1: vender token0(quote) → zeroForOne=true
     */
    fun computeZeroForOne(direction: TradeDirection): Boolean = when (direction) {
        TradeDirection.DEX_SELL -> baseIsToken0
        TradeDirection.DEX_BUY  -> !baseIsToken0
    }

    /**
     * true se o baseToken é ETH nativo (endereço 0x000...000).
     * Quando true, DEX_SELL requer msg.value no Router para liquidar a dívida com o PoolManager.
     * Para ERC-20 (LINK, cbETH), o Router usa allowance — msg.value deve ser zero.
     */
    val baseIsNativeEth: Boolean get() =
        baseToken.address.lowercase() == "0x0000000000000000000000000000000000000000"

    /**
     * Fator de ajuste decimal para converter o preço raw (sqrtPriceX96²) em preço humano.
     *
     * price_raw = token1_units / token0_units (resultado do sqrtPriceX96)
     *
     * Se base=token0: price_human = price_raw × 10^(d_base - d_quote)
     * Se base=token1: price_human = 10^(d_base - d_quote) / price_raw
     *
     * Para todos os pares atuais (base 18 dec / USDC 6 dec): fator = 10^12.
     */
    val decimalAdjustment: java.math.BigDecimal get() =
        java.math.BigDecimal.TEN.pow(baseToken.decimals - quoteToken.decimals)
}

/**
 * Configuração de auto-rebalanceamento CEX para um par.
 * Quando presente em [PairConfig.rebalance], a rotina agendada verifica periodicamente
 * a distribuição de saldo na Coinbase e executa uma ordem de mercado para corrigi-la.
 */
data class PairRebalanceConfig(
    /** Fração-alvo do portfólio CEX no token base (0.50 = 50%). */
    val targetBasePct: Double = 0.50,
    /** Desvio máximo tolerado antes de rebalancear (0.15 = 15 pontos percentuais). */
    val thresholdPct: Double = 0.15,
)

/**
 * Token disponível no CEX que pode ser convertido para USDT quando o token
 * base do par estiver insuficiente para uma conversão oportunista.
 */
data class CexConversionFallback(
    /** Símbolo do token (ex: "ETH"). */
    val symbol: String,
    /** Product ID OKX para o par contra USDT (ex: "ETH-USDT"). */
    val productId: String,
    /** Precisão decimal aceita pelo exchange para este token (ex: 6 para ETH). */
    val baseDecimals: Int = 6,
)

/**
 * Descritor de token — endereço on-chain, símbolo legível e precisão decimal.
 */
data class TokenDescriptor(
    val symbol: String,
    val address: String,
    val decimals: Int,
)
