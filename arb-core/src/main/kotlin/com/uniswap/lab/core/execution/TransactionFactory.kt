package com.uniswap.lab.core.execution

import org.springframework.stereotype.Component
import org.web3j.crypto.Hash
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Fábrica de transações — responsabilidade única: codificação ABI de calldata on-chain.
 *
 * Separa a montagem de bytes Solidity da orquestração Web3j (feita pelo [ExecutionService]).
 *
 * API pública:
 *  - [encodeSwapArgs]    : calldata completo para executeArbi((PoolKey),(SwapParams))
 *  - [computePoolId]     : keccak256(PoolKey) para chamadas de consulta (StateView.getSlot0)
 *  - [decodeRevertReason]: decodifica Error(string) / Panic(uint256)
 *  - [isRevertData]      : detecta se retorno de eth_call é revert ABI-encoded
 */
@Component
class TransactionFactory {

    companion object {
        // ── TickMath boundaries (Uniswap v4) ──────────────────────────────────
        val MIN_SQRT_RATIO_PLUS_ONE  = BigInteger("4295128740")
        val MAX_SQRT_RATIO_MINUS_ONE = BigInteger("1461446703485210103287273052203988822378723970341")
    }

    /** Resultado de [encodeSwapArgs]: calldata pronto para envio + sqrtLimit calculado (para logs). */
    data class EncodedSwap(
        val calldata:  String,
        val sqrtLimit: BigInteger,
    )

    /**
     * Constrói e ABI-encoda o calldata para:
     *   executeArbi((address,address,uint24,int24,address),(bool,int256,uint160))
     *
     * @param currency0       Token0 (já ordenado — menor endereço)
     * @param currency1       Token1 (já ordenado — maior endereço)
     * @param fee             Fee tier da pool (ex.: 3000 = 0.3%)
     * @param tickSpacing     Tick spacing da pool (ex.: 60)
     * @param hooksAddress    Endereço de hooks (zero address se sem hooks)
     * @param zeroForOne      true = SELL ETH→USDC; false = BUY USDC→ETH
     * @param amountSpecified exactIn negativo do token de entrada (em wei / base units)
     * @param execSqrtPrice   sqrtPriceX96 atual da pool de execução
     * @param slippageBps     Tolerância de slippage em basis points
     * @return [EncodedSwap] com calldata hex e sqrtLimit aplicado (para log de diagnóstico)
     */
    fun encodeSwapArgs(
        currency0:       String,
        currency1:       String,
        fee:             Int,
        tickSpacing:     Int,
        hooksAddress:    String,
        zeroForOne:      Boolean,
        amountSpecified: BigInteger,
        execSqrtPrice:   BigInteger,
        slippageBps:     Int,
    ): EncodedSwap {
        val sqrtLimit      = computeSqrtLimit(execSqrtPrice, slippageBps, zeroForOne)
        val selector       = Hash.sha3(
            "executeArbi((address,address,uint24,int24,address),(bool,int256,uint160))".toByteArray()
        ).copyOf(4)
        val poolKeyBytes   = buildPoolKeyBytes(currency0, currency1, fee, tickSpacing, hooksAddress)
        val swapParamBytes = buildSwapParamBytes(zeroForOne, amountSpecified, sqrtLimit)
        val calldata       = "0x" + (selector + poolKeyBytes + swapParamBytes)
            .joinToString("") { "%02x".format(it) }
        return EncodedSwap(calldata = calldata, sqrtLimit = sqrtLimit)
    }

    /**
     * Computa o poolId (keccak256 da ABI-encoding de PoolKey) para chamadas de consulta
     * como StateView.getSlot0(bytes32 poolId).
     */
    fun computePoolId(
        currency0:    String,
        currency1:    String,
        fee:          Int,
        tickSpacing:  Int,
        hooksAddress: String,
    ): ByteArray = Hash.sha3(buildPoolKeyBytes(currency0, currency1, fee, tickSpacing, hooksAddress))

    /**
     * Detecta se o retorno de um eth_call contém dados de revert ABI-encoded.
     *   0x08c379a0 → Error(string)
     *   0x4e487b71 → Panic(uint256)
     */
    fun isRevertData(hex: String?): Boolean {
        val data = (hex ?: "").removePrefix("0x")
        return data.startsWith("08c379a0") || data.startsWith("4e487b71")
    }

    /**
     * Decodifica dados de revert ABI-encoded:
     *   Error(string)  → selector 0x08c379a0
     *   Panic(uint256) → selector 0x4e487b71
     */
    fun decodeRevertReason(hex: String?): String {
        val data = (hex ?: "").removePrefix("0x")
        return when {
            data.startsWith("08c379a0") -> {
                if (data.length < 8 + 64 + 64) return "Error(dados incompletos)"
                try {
                    val strLen = data.substring(8 + 64, 8 + 128).toLong(16).toInt()
                    val strHex = data.substring(8 + 128, minOf(8 + 128 + strLen * 2, data.length))
                    val msg    = strHex.chunked(2).map { it.toInt(16).toChar() }.joinToString("")
                    "Error(\"$msg\")"
                } catch (e: Exception) { "Error(decode falhou)" }
            }
            data.startsWith("4e487b71") -> {
                if (data.length < 72) return "Panic(código desconhecido)"
                "Panic(0x${data.substring(8, 72).toLong(16).toString(16)})"
            }
            else -> {
                if (data.isEmpty()) return "(sem dados)"
                // Custom error Solidity: exibe o selector hex para diagnóstico externo.
                // Para identificar: keccak256("<NomeDoErro>(<params>)")[0:4].
                // Referências: https://openchain.xyz/signatures  |  cast sig "<NomeDoErro>()"
                val selector = data.take(8).uppercase()
                if (data.length >= 8) "CustomError(0x$selector)" else "0x${data.uppercase()}"
            }
        }
    }

    // ─── Private encoding helpers ─────────────────────────────────────────────

    /**
     * ABI-encodes PoolKey como 160 bytes (5 slots de 32 bytes cada).
     * Cada campo é right-aligned conforme o padrão ABI do Solidity.
     *
     * Layout:
     *   bytes   0– 31 : address currency0
     *   bytes  32– 63 : address currency1
     *   bytes  64– 95 : uint24  fee
     *   bytes  96–127 : int24   tickSpacing
     *   bytes 128–159 : address hooksAddress
     */
    private fun buildPoolKeyBytes(
        currency0:    String,
        currency1:    String,
        fee:          Int,
        tickSpacing:  Int,
        hooksAddress: String,
    ): ByteArray {
        val buf = ByteArray(160)
        fun writeAddress(hex: String, offset: Int) {
            hex.removePrefix("0x").lowercase().padStart(40, '0')
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                .copyInto(buf, offset + 12)  // 20-byte address right-aligned em slot de 32
        }
        fun writeUint(value: Long, offset: Int) {
            var v = value
            for (i in 31 downTo 0) {
                buf[offset + i] = (v and 0xFF).toByte()
                v = v ushr 8
                if (v == 0L) break
            }
        }
        writeAddress(currency0,         0)
        writeAddress(currency1,        32)
        writeUint(fee.toLong(),         64)
        writeUint(tickSpacing.toLong(), 96)
        writeAddress(hooksAddress,     128)
        return buf
    }

    /**
     * ABI-encodes SwapParams como 96 bytes:
     *   slot 0 (bytes  0–31): bool zeroForOne
     *   slot 1 (bytes 32–63): int256 amountSpecified (two's complement, sign-extended)
     *   slot 2 (bytes 64–95): uint160 sqrtPriceLimitX96
     */
    private fun buildSwapParamBytes(
        zeroForOne:      Boolean,
        amountSpecified: BigInteger,
        sqrtPriceLimit:  BigInteger,
    ): ByteArray {
        val buf = ByteArray(96)
        buf[31] = if (zeroForOne) 1 else 0
        val amtRaw   = amountSpecified.toByteArray()
        val signFill = if (amountSpecified.signum() < 0) 0xFF.toByte() else 0.toByte()
        for (i in 32 until 64) buf[i] = signFill
        val amtLen = minOf(amtRaw.size, 32)
        amtRaw.copyInto(buf, 64 - amtLen, maxOf(0, amtRaw.size - 32), amtRaw.size)
        val limRaw = sqrtPriceLimit.toByteArray()
            .let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val limLen = minOf(limRaw.size, 20)
        limRaw.copyInto(buf, 96 - limLen, limRaw.size - limLen, limRaw.size)
        return buf
    }

    /**
     * Calcula sqrtPriceLimit aplicando slippage sobre o sqrtPriceX96 atual da pool,
     * com clamp nos limites de TickMath para evitar revert por preço inválido.
     */
    private fun computeSqrtLimit(
        execSqrtPrice: BigInteger,
        slippageBps:   Int,
        zeroForOne:    Boolean,
    ): BigInteger {
        val factor = computeSqrtSlippageFactor(slippageBps, zeroForOne)
        return if (zeroForOne)
            BigDecimal(execSqrtPrice).multiply(factor)
                .setScale(0, RoundingMode.FLOOR).toBigInteger()
                .coerceAtLeast(MIN_SQRT_RATIO_PLUS_ONE)
        else
            BigDecimal(execSqrtPrice).multiply(factor)
                .setScale(0, RoundingMode.CEILING).toBigInteger()
                .coerceAtMost(MAX_SQRT_RATIO_MINUS_ONE)
    }

    /**
     * Constrói o fator de ajuste de sqrtPriceX96 a partir de slippage em basis points.
     * SELL (zeroForOne=true) → aplica (1 − s); BUY → aplica (1 + s), onde s = bps / 10_000.
     * Retorna sqrt(factor) para aplicação directa sobre sqrtPriceX96.
     */
    private fun computeSqrtSlippageFactor(slippageBps: Int, zeroForOne: Boolean): BigDecimal {
        if (slippageBps <= 0) return BigDecimal.ONE
        val s      = slippageBps.toDouble() / 10_000.0
        val factor = if (zeroForOne) 1.0 - s else 1.0 + s
        return BigDecimal.valueOf(kotlin.math.sqrt(factor))
    }
}
