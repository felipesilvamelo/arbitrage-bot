package com.uniswap.lab.core.execution

import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.core.execution.TransactionFactory
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Leitura de estado on-chain das pools Uniswap V4 via StateView.
 *
 * Responsabilidade única: consultar o contrato StateView para obter preço,
 * liquidez e descoberta de fee tier — sem efeitos colaterais on-chain.
 *
 * Métodos principais:
 *  - [fetchDexPrice] — preço humano (USDC/base) da pool do par
 *  - [fetchPoolLiquidity] — liquidez in-range atual (uint128)
 *  - [discoverActivePool] — descobre o fee tier ativo no startup
 */
@Service
class PoolStateReader(
    private val web3j:      Web3j,
    private val txFactory:  TransactionFactory,
) {
    private val log = LoggerFactory.getLogger(PoolStateReader::class.java)

    companion object {
        private const val STATE_VIEW_ADDRESS = "0xa3c0c9b65bad0b08107aa264b0f3db444b867a71"
        private val TWO_POW_96        = BigDecimal("79228162514264337593543950336")
        private val DECIMAL_ADJUSTMENT = BigDecimal("1000000000000") // 10^12 (18−6 decimais)

        /**
         * Fee tiers padrão do Uniswap V4 e seus tick spacings correspondentes.
         * Usados pela descoberta automática de pool no startup.
         */
        val KNOWN_FEE_TIERS = listOf(100 to 1, 500 to 10, 3000 to 60, 10000 to 200)
    }

    // ─── DEX price ────────────────────────────────────────────────────────────

    /**
     * Lê sqrtPriceX96 da pool do par informado via StateView.getSlot0(bytes32 poolId).
     *
     * Lança exceção em falhas de RPC (para que o caller possa fazer retry).
     * Retorna null se a pool não estiver inicializada (sem retry).
     *
     * @return preço humano (USDC/base) ou null se a pool não estiver inicializada
     */
    fun fetchDexPrice(pair: PairConfig): BigDecimal? {
        val (c0, c1) = sortedTokens(pair)
        val poolId   = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
        val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

        if (response.hasError())
            throw RuntimeException("StateView.getSlot0 falhou [${pair.id}]: ${response.error.message}")

        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) {
            log.warn("[DEX][{}] Pool não encontrada (fee={}, tickSpacing={}).",
                pair.id, pair.poolFee, pair.poolTickSpacing)
            return null
        }
        val resultBytes  = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val sqrtPriceX96 = BigInteger(1, resultBytes.copyOfRange(0, 32))
        if (sqrtPriceX96 == BigInteger.ZERO) {
            log.warn("[DEX][{}] Pool não inicializada — sqrtPriceX96=0.", pair.id)
            return null
        }

        val sqrtRatio = BigDecimal(sqrtPriceX96).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
        val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)

        return if (pair.baseIsToken0) {
            priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
        } else {
            pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)
        }
    }

    // ─── Liquidity ────────────────────────────────────────────────────────────

    /**
     * Lê a liquidez in-range atual da pool V4 via StateView.getLiquidity(bytes32 poolId).
     *
     * Retorna uint128 (liquidez do tick ativo) ou null em caso de erro RPC.
     * Usado pelo [com.uniswap.lab.engine.ArbEngine] para calcular impacto de preço
     * em tempo real — eliminando a estimativa estática [PairConfig.priceImpactEstPct].
     */
    fun fetchPoolLiquidity(pair: PairConfig): BigInteger? {
        val (c0, c1) = sortedTokens(pair)
        val poolId   = txFactory.computePoolId(c0, c1, pair.poolFee, pair.poolTickSpacing, pair.hooksAddress)
        val selector = Hash.sha3("getLiquidity(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()
        if (response.hasError() || response.value.isNullOrEmpty()) return null
        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) return null
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return BigInteger(1, bytes.copyOfRange(0, 32))
    }

    // ─── Pool discovery ───────────────────────────────────────────────────────

    /**
     * Retorna preço e fee tier de todas as pools V4 ativas para [pair].
     *
     * Itera [KNOWN_FEE_TIERS] em paralelo sequencial e coleta todas as pools com
     * sqrtPriceX96 > 0 (inicializadas). Usado pelo Smart Order Routing (SOR) do
     * [com.uniswap.lab.engine.ArbEngine] quando [com.uniswap.lab.domain.models.PairConfig.multiFeeEnabled]
     * é true — permite selecionar o fee tier com melhor spread líquido a cada ciclo.
     *
     * @return lista de [PoolPriceOffer] para cada pool ativa; vazia se nenhuma pool existir
     */
    fun fetchAllActivePrices(pair: PairConfig): List<PoolPriceOffer> {
        val (c0, c1) = sortedTokens(pair)
        return KNOWN_FEE_TIERS.mapNotNull { (fee, tickSpacing) ->
            val sqrt = probePoolSqrtPrice(c0, c1, fee, tickSpacing, pair.hooksAddress)
                ?: return@mapNotNull null
            if (sqrt == BigInteger.ZERO) return@mapNotNull null

            val sqrtRatio = BigDecimal(sqrt).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
            val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
            val price = if (pair.baseIsToken0)
                priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)

            PoolPriceOffer(feeTier = fee, tickSpacing = tickSpacing, price = price)
        }
    }

    /**
     * Descobre o fee tier ativo da pool V4 para [pair] tentando todos os tiers conhecidos.
     *
     * Percorre [KNOWN_FEE_TIERS] em ordem crescente (mais barato primeiro) e retorna
     * o primeiro tier onde [StateView.getSlot0] retorna sqrtPriceX96 > 0.
     *
     * Uso principal: validação de startup em [com.uniswap.lab.app.config.PairEngineConfig]
     * para detectar divergência entre o fee configurado no YAML e o pool real on-chain.
     *
     * @return [PoolDiscovery] com fee tier ativo e preço atual, ou null se nenhuma pool existir
     */
    fun discoverActivePool(pair: PairConfig): PoolDiscovery? {
        val (c0, c1) = sortedTokens(pair)
        for ((fee, tickSpacing) in KNOWN_FEE_TIERS) {
            val sqrt = probePoolSqrtPrice(c0, c1, fee, tickSpacing, pair.hooksAddress)
                ?: continue
            if (sqrt == BigInteger.ZERO) continue

            val sqrtRatio = BigDecimal(sqrt).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
            val priceRaw  = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
            val price = if (pair.baseIsToken0)
                priceRaw.multiply(pair.decimalAdjustment).setScale(4, RoundingMode.HALF_UP)
            else
                pair.decimalAdjustment.divide(priceRaw, 4, RoundingMode.HALF_UP)

            return PoolDiscovery(fee, tickSpacing, price)
        }
        return null
    }

    /**
     * Tenta ler sqrtPriceX96 de uma pool V4 específica via StateView.getSlot0.
     * Retorna null (sem lançar exceção) se a pool não existir ou se ocorrer erro de RPC.
     */
    private fun probePoolSqrtPrice(
        c0: String, c1: String, fee: Int, tickSpacing: Int, hooks: String,
    ): BigInteger? {
        return try {
            val poolId   = txFactory.computePoolId(c0, c1, fee, tickSpacing, hooks)
            val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
            val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
            val response = web3j.ethCall(
                Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata),
                DefaultBlockParameterName.LATEST,
            ).send()
            if (response.hasError() || response.value.isNullOrEmpty()) return null
            val hex = response.value.removePrefix("0x")
            if (hex.length < 64) return null
            BigInteger(1, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyOfRange(0, 32))
        } catch (_: Exception) { null }
    }

    // ─── Token ordering ───────────────────────────────────────────────────────

    /** Ordena tokens do par para compatibilidade com Uniswap V4 (endereço crescente). */
    private fun sortedTokens(pair: PairConfig): Pair<String, String> =
        if (pair.baseToken.address.lowercase() < pair.quoteToken.address.lowercase())
            pair.baseToken.address to pair.quoteToken.address
        else
            pair.quoteToken.address to pair.baseToken.address

    // ─── Data classes ─────────────────────────────────────────────────────────

    /**
     * Resultado da descoberta automática de pool via [discoverActivePool].
     */
    data class PoolDiscovery(
        val feeTier: Int,
        val tickSpacing: Int,
        val price: BigDecimal,
    )

    /**
     * Oferta de preço de uma pool V4 ativa — retornada por [fetchAllActivePrices].
     * Usada pelo Smart Order Routing para selecionar o fee tier com melhor spread líquido.
     */
    data class PoolPriceOffer(
        val feeTier: Int,
        val tickSpacing: Int,
        val price: BigDecimal,
    )
}
