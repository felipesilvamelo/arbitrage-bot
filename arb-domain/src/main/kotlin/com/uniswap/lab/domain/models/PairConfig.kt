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
     * Floor e fallback de impacto de preço para o filtro de P&L.
     *
     * null (padrão) = valor ainda não calibrado; [ArbEngine] usa o default interno
     *   [ArbEngine.DEFAULT_PRICE_IMPACT_EST_PCT] (0.0005 = 5 bps).
     * Valor não-nulo = calibrado pelo [ThresholdCalibrationRunner] com base na
     *   liquidez real da pool no startup, ou configurado manualmente.
     *
     * Pools com baixa liquidez recebem valores maiores automaticamente (ex: 0.005 = 50 bps).
     * Sobrescreva manualmente no banco para desabilitar a re-calibração quando
     *   `arbitrage.auto-tune.overwrite=false`.
     */
    val priceImpactEstPct: BigDecimal? = null,

    /**
     * Multiplicador mínimo de lucro sobre custo total (gas + fees).
     * Lucro bruto deve ser >= minProfitCostRatio × custo total.
     * null (padrão) = filtro desabilitado; usa apenas minNetProfitUsd absoluto.
     */
    val minProfitCostRatio: BigDecimal? = null,

    /**
     * Divergência máxima tolerada entre o fill real da CEX e o preço de mercado
     * após o trade antes de acionar alerta de self-arbitrage em [HedgedExecutionService].
     *
     * null = usa [HedgedExecutionService.DEFAULT_SELF_ARB_THRESHOLD] (0.02 = 2%).
     * Pares com menor liquidez (altcoins) podem precisar de threshold maior (ex: 0.05 = 5%)
     * para evitar falsos positivos em condições de book raso.
     */
    val selfArbThresholdPct: BigDecimal? = null,

    /**
     * Protocolo DEX desta pool.
     *
     * Determina qual adapter de execução e leitura de preço será usado pelo DexAdapterRegistry.
     * Padrão [DexProtocol.UNISWAP_V4] para retrocompatibilidade com todos os pares existentes.
     *
     * [DexProtocol.UNISWAP_V3] requer `blockchain.uniswap-v3.enabled=true` no application.yml —
     * caso contrário o startup falha com mensagem clara antes de qualquer execução.
     */
    val dexProtocol: DexProtocol = DexProtocol.UNISWAP_V4,

    /**
     * Multiplicador de margem aplicado na VERIFICAÇÃO de saldo USDT da CEX antes de uma DEX_SELL.
     * Protege contra variação de preço entre a verificação e a execução da ordem.
     *
     * IMPORTANTE: NÃO infla o tamanho da ordem — afeta somente [ArbEngine.checkCexBalance].
     * null = usa 1.005 (0.5% de margem). Pares muito voláteis podem exigir 1.01 (1%).
     * O valor mínimo razoável é 1.001 (0.1%); nunca use < 1.0 (underestima saldo necessário).
     */
    val cexBalanceBufferPct: BigDecimal? = null,

    /**
     * Slippage máximo (em basis points) tolerado ao consumir o book da CEX para
     * dimensionar o trade. Usado por [com.uniswap.lab.engine.BaseArbEngine] no cálculo
     * de `maxSafeSize` via `PairInventoryService.computeMaxTradeSizeForSlippage`.
     *
     * Default 10 bps — adequado para pares profundos (ETH/USDC). Pares com spread
     * típico maior (altcoins) devem aumentar este valor para evitar rejeições
     * artificiais como `NO_LIQUIDITY` em oportunidades reais.
     */
    val maxBookSlippageBps: Int = 10,

    /**
     * Override por par do guard dinâmico de funding fees acumuladas (% do nocional).
     * Quando definido, sobrepõe `arbitrage.exit.perp-funding-guard-pct` apenas para
     * este par no `ExitEngineService.evaluateEntry`.
     *
     * null (padrão) = usa o valor global do `ExitEngineProperties.perpFundingGuardPct`.
     * Útil para diferenciar pares de alta liquidez (ETH/BTC, funding baixo) de altcoins
     * com funding historicamente mais volátil.
     */
    val perpFundingGuardPct: BigDecimal? = null,

    /**
     * Fração máxima da liquidez da CEX (dentro de [maxBookSlippageBps]) que o trade
     * planejado pode consumir antes de ser rejeitado como `SELF_ARB_RISK`.
     *
     * Se `tradeSizeBase > maxSafeSize × selfArbBookDepthRatio`, o [BaseArbEngine]
     * aborta a execução — agredir o book além desse limite caracteriza movimento
     * contra si mesmo (o bot move o preço e invalida o próprio spread).
     *
     * Default 0.9 (90%). Pares em que o bot é participante dominante do book
     * devem reduzir para 0.5–0.7.
     */
    val selfArbBookDepthRatio: BigDecimal = BigDecimal("0.9"),

    // ── Smart Order Routing — DEX ─────────────────────────────────────────────

    /**
     * Quando true, o [com.uniswap.lab.engine.ArbEngine] ignora [poolFee] fixo e escaneia
     * todos os fee tiers V4 conhecidos (0.01%, 0.05%, 0.3%, 1%) a cada ciclo.
     * Seleciona o fee tier com maior spread líquido (spread bruto − poolFee).
     * Triplica ou mais as chances de capturar spreads em altcoins com liquidez fragmentada.
     *
     * false (padrão) = usa [poolFee] configurado no banco — comportamento original.
     */
    val multiFeeEnabled: Boolean = false,

    // ── Smart Order Routing — CEX ─────────────────────────────────────────────

    /**
     * Lista de exchanges CEX candidatas para este par.
     *
     * Não existe exchange "primária" — todas são candidatas iguais. O [CexRouter] seleciona
     * a melhor a cada ciclo com base no bid/ask real. O único requisito operacional é que
     * ao menos uma exchange desta lista esteja globalmente habilitada em
     * `arbitrage.exchanges.*`. Se nenhuma estiver, o bot falha no startup com erro claro.
     *
     * Populado a partir da tabela `pair_cex_configs` (relação N-N par ↔ exchange).
     */
    val cexCandidates: List<CexExchangeConfig> = emptyList(),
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
 * Descritor de token — endereço on-chain, símbolo legível e precisão decimal.
 */
data class TokenDescriptor(
    val symbol: String,
    val address: String,
    val decimals: Int,
)
