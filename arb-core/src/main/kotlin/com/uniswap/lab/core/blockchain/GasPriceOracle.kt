package com.uniswap.lab.core.blockchain

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import java.math.BigInteger

/**
 * Oracle de gas price para transações EIP-1559 na Base L2.
 *
 * Fornece [maxFeePerGas] e [maxPriorityFeePerGas] atualizados a cada chamada,
 * calculados a partir do baseFee do bloco mais recente.
 *
 * Fórmula:
 *   maxPriorityFeePerGas = eth_maxPriorityFeePerGas (sugerido pelo nó), com fallback de 0.1 gwei
 *   maxFeePerGas         = baseFee × 2 + maxPriorityFeePerGas (garante inclusão em 1 bloco)
 *   Teto absoluto        = [MAX_FEE_CAP] = 10 gwei (proteção contra spikes de gas)
 *
 * O [effectiveGasPriceWei] retornado deve ser usado no cálculo do dynamicFloor.
 */
@Service
class GasPriceOracle(private val web3j: Web3j) {

    private val log = LoggerFactory.getLogger(GasPriceOracle::class.java)

    @Volatile private var cachedParams:     Eip1559Params? = null
    @Volatile private var cacheFetchedAtMs: Long           = 0L

    companion object {
        /** Fallback de priority fee quando o nó não suporta eth_maxPriorityFeePerGas. */
        val DEFAULT_PRIORITY_FEE: BigInteger = BigInteger.valueOf(100_000_000L) // 0.1 gwei

        /** Teto absoluto de maxFeePerGas — impede overpayment em spikes de baseFee. */
        val MAX_FEE_CAP: BigInteger = BigInteger.valueOf(10_000_000_000L) // 10 gwei

        /** Tempo máximo de reuso dos parâmetros de gas. Base L2 tem baseFee estável —
         *  30s de cache reduz 4× as chamadas ao nó sem perda de precisão relevante.
         *  Em 30s o baseFee na Base L2 varia tipicamente <2%, imperceptível no dynamicFloor. */
        private const val CACHE_TTL_MS = 30_000L
    }

    data class Eip1559Params(
        val maxPriorityFeePerGas: BigInteger,
        val maxFeePerGas: BigInteger,
        /** baseFee lido do bloco — útil para estimativa de custo no dynamicFloor. */
        val baseFee: BigInteger,
    ) {
        /** Preço efetivo para estimativa de custo: maxFeePerGas (worst-case). */
        val effectiveGasPriceWei: BigInteger get() = maxFeePerGas
    }

    /**
     * Retorna parâmetros EIP-1559, reutilizando o cache se ainda válido.
     *
     * Chamado no hot-path antes de cada estimativa de custo de gas. O cache de
     * [CACHE_TTL_MS] reduz 2 RPCs por tick (ethGetBlockByNumber + ethMaxPriorityFeePerGas)
     * sem perda de precisão: o baseFee na Base L2 varia <5% em 15s.
     *
     * @return [Eip1559Params] calculados, ou fallback seguro em caso de falha RPC.
     */
    fun fetchEip1559Params(): Eip1559Params {
        val now = System.currentTimeMillis()
        val cached = cachedParams
        if (cached != null && (now - cacheFetchedAtMs) < CACHE_TTL_MS) return cached
        return try {
            val block = web3j.ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false)
                .send().block
            val baseFee = block?.baseFeePerGas ?: DEFAULT_PRIORITY_FEE

            val priorityFee = try {
                web3j.ethMaxPriorityFeePerGas().send().maxPriorityFeePerGas
                    ?: DEFAULT_PRIORITY_FEE
            } catch (e: Exception) {
                log.debug("[GAS] eth_maxPriorityFeePerGas não suportado — usando fallback de 0.1 gwei")
                DEFAULT_PRIORITY_FEE
            }

            // maxFeePerGas = 2 × baseFee + priorityFee garante inclusão mesmo se baseFee dobrar
            val maxFee = baseFee.multiply(BigInteger.TWO).add(priorityFee).min(MAX_FEE_CAP)

            log.debug(
                "[GAS] EIP-1559: baseFee={}gwei priority={}gwei maxFee={}gwei",
                toGwei(baseFee), toGwei(priorityFee), toGwei(maxFee),
            )

            Eip1559Params(
                maxPriorityFeePerGas = priorityFee,
                maxFeePerGas         = maxFee,
                baseFee              = baseFee,
            ).also { cachedParams = it; cacheFetchedAtMs = now }
        } catch (e: Exception) {
            log.warn("[GAS] Falha ao buscar gas price do nó — usando fallback: {}", e.message)
            Eip1559Params(
                maxPriorityFeePerGas = DEFAULT_PRIORITY_FEE,
                maxFeePerGas         = DEFAULT_PRIORITY_FEE.multiply(BigInteger.TWO),
                baseFee              = DEFAULT_PRIORITY_FEE,
            )
        }
    }

    private fun toGwei(wei: BigInteger): String =
        "%.4f".format(wei.toBigDecimal().divide(java.math.BigDecimal("1000000000")))
}
