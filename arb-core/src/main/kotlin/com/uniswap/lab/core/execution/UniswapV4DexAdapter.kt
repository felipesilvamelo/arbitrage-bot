package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.dex.DexSwapPort
import com.uniswap.lab.domain.dex.DexSwapResult
import com.uniswap.lab.domain.dex.PoolDiscovery
import com.uniswap.lab.domain.dex.PoolPriceOffer
import com.uniswap.lab.domain.models.DexProtocol
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Adapter DEX para o protocolo Uniswap V4 na rede Base.
 *
 * Implementa [DexSwapPort] delegando para [ExecutionService] (execução de swaps)
 * e [PoolStateReader] (leitura de preço, liquidez e descoberta de pool).
 *
 * Padrão: todos os pares com [PairConfig.dexProtocol] = [DexProtocol.UNISWAP_V4]
 * são roteados para este adapter pelo [DexAdapterRegistry].
 *
 * NÃO contém lógica de execução própria — delega integralmente para os serviços
 * existentes, preservando 100% do comportamento atual sem nenhuma regressão.
 */
@Service
class UniswapV4DexAdapter(
    private val executionService: ExecutionService,
    private val poolStateReader:  PoolStateReader,
) : DexSwapPort {

    override val protocol: DexProtocol = DexProtocol.UNISWAP_V4

    override fun executeSwap(
        pair:                PairConfig,
        direction:           TradeDirection,
        amount:              BigDecimal,
        dexPrice:            BigDecimal,
        slippageOverrideBps: Int?,
    ): DexSwapResult {
        val result = executionService.executePairTrade(
            pair                 = pair,
            direction            = direction,
            amount               = amount,
            dexPrice             = dexPrice,
            slippageOverrideBps  = slippageOverrideBps,
        )
        return DexSwapResult(
            success            = result.success,
            txHash             = result.txHash,
            revertReason       = result.revertReason,
            gasUsed            = result.gasUsed,
            actualOutputAmount = result.actualOutputAmount,
        )
    }

    override fun fetchPrice(pair: PairConfig): BigDecimal? =
        poolStateReader.fetchDexPrice(pair)

    override fun fetchLiquidity(pair: PairConfig): BigInteger? =
        poolStateReader.fetchPoolLiquidity(pair)

    override fun discoverPool(pair: PairConfig): PoolDiscovery? =
        poolStateReader.discoverActivePool(pair)?.let { d ->
            PoolDiscovery(feeTier = d.feeTier, tickSpacing = d.tickSpacing, price = d.price)
        }

    override fun fetchAllActivePrices(pair: PairConfig): List<PoolPriceOffer> =
        poolStateReader.fetchAllActivePrices(pair).map { o ->
            PoolPriceOffer(feeTier = o.feeTier, tickSpacing = o.tickSpacing, price = o.price)
        }

    override fun checkBalance(
        pair:           PairConfig,
        direction:      TradeDirection,
        amount:         BigDecimal,
        dexPrice:       BigDecimal,
        ethBalance:     BigDecimal,
        preloadedBase:  BigDecimal?,
        preloadedQuote: BigDecimal?,
    ): Boolean = executionService.checkPairTradeBalance(
        pair           = pair,
        direction      = direction,
        amount         = amount,
        dexPrice       = dexPrice,
        ethBalance     = ethBalance,
        preloadedBase  = preloadedBase,
        preloadedQuote = preloadedQuote,
    )
}
