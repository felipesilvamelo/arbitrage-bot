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

    companion object {
        /** Fallback de priority fee quando o nó não suporta eth_maxPriorityFeePerGas. */
        val DEFAULT_PRIORITY_FEE: BigInteger = BigInteger.valueOf(100_000_000L) // 0.1 gwei

        /** Teto absoluto de maxFeePerGas — impede overpayment em spikes de baseFee. */
        val MAX_FEE_CAP: BigInteger = BigInteger.valueOf(10_000_000_000L) // 10 gwei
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
     * Busca parâmetros EIP-1559 atualizados do nó RPC.
     * Chamado no hot-path antes de cada transação on-chain.
     *
     * @return [Eip1559Params] calculados, ou fallback seguro em caso de falha RPC.
     */
    fun fetchEip1559Params(): Eip1559Params {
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
            )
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
