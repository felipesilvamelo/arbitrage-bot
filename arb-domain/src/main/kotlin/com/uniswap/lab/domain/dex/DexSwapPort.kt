package com.uniswap.lab.domain.dex

import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Port hexagonal de execução DEX.
 *
 * Define o contrato que qualquer adapter de exchange descentralizada deve implementar
 * para ser compatível com o [com.uniswap.lab.core.execution.DexAdapterRegistry].
 *
 * Adapters concretos:
 *  - UniswapV4DexAdapter (arb-core) — implementação atual via custom router executeArbi()
 *  - UniswapV3DexAdapter (arb-core) — SwapRouter02.exactInputSingle() para pares ERC-20
 *
 * Regra de Ouro (Delta-Neutra):
 *  - Nenhuma implementação deve usar mid-price para execução — sempre profundidade de book.
 *  - O [executeSwap] deve retornar o output REAL do swap (delta de saldo pós-confirmação).
 */
interface DexSwapPort {

    /** Protocolo identificado por este adapter — chave do [DexAdapterRegistry]. */
    val protocol: DexProtocol

    /**
     * Executa um swap na DEX para o par informado.
     *
     * @param pair            Configuração do par (tokens, pool, decimais)
     * @param direction       Direção do trade (DEX_BUY ou DEX_SELL)
     * @param amount          Volume em unidades humanas do base token
     * @param dexPrice        Preço DEX atual (USDC por base)
     * @param slippageOverrideBps Override de slippage (null = usa default global)
     * @return [DexSwapResult] com sucesso/falha, txHash e output real do swap
     */
    fun executeSwap(
        pair:                PairConfig,
        direction:           TradeDirection,
        amount:              BigDecimal,
        dexPrice:            BigDecimal,
        slippageOverrideBps: Int? = null,
    ): DexSwapResult

    /**
     * Retorna o preço atual da pool em USDC por unidade de base token.
     * Retorna null se a pool não estiver inicializada ou em caso de erro RPC.
     */
    fun fetchPrice(pair: PairConfig): BigDecimal?

    /**
     * Retorna a liquidez in-range atual da pool (uint128).
     * Retorna null em caso de erro RPC ou pool não encontrada.
     */
    fun fetchLiquidity(pair: PairConfig): BigInteger?

    /**
     * Descobre a pool ativa para o par tentando todos os fee tiers conhecidos.
     * Retorna null se nenhuma pool existir on-chain.
     */
    fun discoverPool(pair: PairConfig): PoolDiscovery?

    /**
     * Retorna preço e fee tier de todas as pools ativas para o par.
     * Usado pelo Smart Order Routing quando [PairConfig.multiFeeEnabled] = true.
     */
    fun fetchAllActivePrices(pair: PairConfig): List<PoolPriceOffer>

    /**
     * Verifica se o saldo na carteira é suficiente para executar o trade.
     *
     * @param pair           Configuração do par
     * @param direction      Direção do trade
     * @param amount         Volume em unidades humanas do base token
     * @param dexPrice       Preço DEX atual (USDC por base)
     * @param ethBalance     Saldo ETH da carteira (para gás)
     * @param preloadedBase  Saldo pré-lido do base token (evita RPC extra)
     * @param preloadedQuote Saldo pré-lido do quote token / USDC (evita RPC extra)
     * @return true se o saldo é suficiente para executar o trade
     */
    fun checkBalance(
        pair:           PairConfig,
        direction:      TradeDirection,
        amount:         BigDecimal,
        dexPrice:       BigDecimal,
        ethBalance:     BigDecimal,
        preloadedBase:  BigDecimal? = null,
        preloadedQuote: BigDecimal? = null,
    ): Boolean
}

/**
 * Resultado de uma execução DEX — substitui [com.uniswap.lab.core.execution.ExecutionService.PairTradeResult].
 *
 * [actualOutputAmount]: output real do swap em unidades humanas do token base.
 *  - DEX_BUY (exactIn de USDC): capturado via delta de saldo pós-confirmação.
 *  - DEX_SELL (exactIn de base): igual ao amount de entrada (semântica exactIn).
 *  - null: não foi possível capturar (erro de RPC pós-confirmação).
 */
data class DexSwapResult(
    val success:            Boolean,
    val txHash:             String?     = null,
    val revertReason:       String?     = null,
    val gasUsed:            Long?       = null,
    val actualOutputAmount: BigDecimal? = null,
)

/**
 * Resultado da descoberta automática de pool via [DexSwapPort.discoverPool].
 */
data class PoolDiscovery(
    val feeTier:     Int,
    val tickSpacing: Int,
    val price:       BigDecimal,
)

/**
 * Oferta de preço de uma pool ativa — retornada por [DexSwapPort.fetchAllActivePrices].
 * Usada pelo Smart Order Routing para selecionar o fee tier com melhor spread líquido.
 */
data class PoolPriceOffer(
    val feeTier:     Int,
    val tickSpacing: Int,
    val price:       BigDecimal,
)
