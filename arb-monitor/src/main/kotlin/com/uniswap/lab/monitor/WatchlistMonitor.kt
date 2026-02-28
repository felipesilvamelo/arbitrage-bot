package com.uniswap.lab.monitor

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Par de token monitorado passivamente pelo Radar.
 *
 * @param ticker    Nome do ativo no Coinbase (ex: "UNI" → consulta "UNI-USD").
 * @param tokenAddr Endereço do token ERC-20 na Base mainnet.
 * @param fee       Fee tier da pool V4 (ex: 3000 = 0.3%).
 * @param decimals  Decimais do token (normalmente 18).
 */
data class WatchlistPair(
    val ticker:    String,
    val tokenAddr: String,
    val fee:       Int,
    val decimals:  Int,
)

/**
 * Radar passivo — observa spreads CEX/DEX para tokens da [WATCHLIST].
 *
 * Opera em ciclo [@Scheduled] completamente independente do loop de arbitragem
 * no [com.uniswap.lab.engine.eth.EthArbEngine]. Nunca executa trades.
 *
 * Ativado somente quando [monitoringEnabled] = true (via YAML).
 */
@Service
class WatchlistMonitor(
    private val web3j:     Web3j,
    private val priceFeed: CoinbasePriceFeed,
    @Value("\${arbitrage.monitoring.enabled:false}")
    private val monitoringEnabled: Boolean,
) {
    private val log = LoggerFactory.getLogger(WatchlistMonitor::class.java)

    companion object {
        private const val STATE_VIEW_ADDRESS = "0xa3c0c9b65bad0b08107aa264b0f3db444b867a71"
        private const val USDC_ADDRESS       = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
        private val TWO_POW_96               = BigDecimal("79228162514264337593543950336")
        private val HUNDRED                  = BigDecimal("100")

        /**
         * Tokens monitorados vs USDC em pools V4 sem hooks.
         * Endereços na Base mainnet — ajustar se a pool não for encontrada.
         */
        val WATCHLIST = listOf(
            // Todos os endereços são da Base mainnet
            // cbETH — correlação direta Coinbase/DEX, boa referência de preço
            WatchlistPair(ticker = "CBETH",   tokenAddr = "0x2Ae3F1Ec7F1F5012CFEab0185df7aa3cf0352119", fee = 3000, decimals = 18),
            // AERO — maior DEX da Base, volume massivo
            WatchlistPair(ticker = "AERO",    tokenAddr = "0x94018130D51443c2237Ff01191aBD069Df8f766E", fee = 3000, decimals = 18),
            // DEGEN — alta volatilidade, spreads frequentemente exploráveis
            WatchlistPair(ticker = "DEGEN",   tokenAddr = "0x4edbc967E819Ce933d27680ee9f02302324e037E", fee = 3000, decimals = 18),
            // VIRTUAL — token de IA com volume crescente na Base
            WatchlistPair(ticker = "VIRTUAL", tokenAddr = "0x0b3e32845582222397108a4ec5b8103c127c83a4", fee = 3000, decimals = 18),
        )
    }

    /**
     * Varre a [WATCHLIST] a cada 10 s e loga o spread CEX/DEX para cada par.
     * Ciclo totalmente independente do loop de arbitragem.
     */
    @Scheduled(fixedDelay = 10_000)
    fun monitorWatchlist() {
        if (!monitoringEnabled) return
        for (pair in WATCHLIST) {
            val cexPrice = priceFeed.getLatestPriceFor("${pair.ticker}-USD") ?: continue

            // Experimenta todas as fee tiers relevantes da mais baixa para a mais alta.
            // fee 100 (0.01%) usa tickSpacing=1 — raro mas possível em stables/LSTs.
            val feesToTry = listOf(100, 500, 3000)
            var dexPrice: BigDecimal? = null
            var usedFee = pair.fee
            for (fee in feesToTry) {
                dexPrice = try {
                    fetchTokenDexPriceVsUsdc(pair.tokenAddr, pair.decimals, fee)
                } catch (ex: Exception) {
                    log.debug("[RADAR] {} (fee={}) — exceção ao buscar preço DEX: {}", pair.ticker, fee, ex.message)
                    null
                }
                if (dexPrice != null) { usedFee = fee; break }
            }

            if (dexPrice == null) {
                log.warn(
                    "[RADAR] {} — preço DEX não disponível (fees tentadas: {}). " +
                    "Verifique se a pool existe no StateView ou se há erro de RPC.",
                    pair.ticker, feesToTry,
                )
                continue
            }

            val spread    = cexPrice.subtract(dexPrice).abs()
                .divide(cexPrice, 8, RoundingMode.HALF_UP)
            val spreadPct = spread.multiply(HUNDRED).setScale(4, RoundingMode.HALF_UP)

            log.info(
                "[RADAR] {}: Spread {}% | DEX: \${} | CEX: \${} (fee={})",
                pair.ticker,
                spreadPct.toPlainString(),
                dexPrice.setScale(4, RoundingMode.HALF_UP).toPlainString(),
                cexPrice.setScale(4, RoundingMode.HALF_UP).toPlainString(),
                usedFee,
            )
        }
    }

    // ─── DEX price via StateView ──────────────────────────────────────────────

    /**
     * Consulta o preço de [tokenAddr] vs USDC via StateView.getSlot0() na V4.
     *
     * Ordenação de moedas: currency0 < currency1 por endereço numérico.
     *
     * Fórmula:
     *   priceRaw = (sqrtPriceX96 / 2^96)^2 = c1_raw / c0_raw
     *
     *   Se token = c0 (token < USDC): USDC/TOKEN = priceRaw × 10^(decimals−6)
     *   Se USDC = c0 (USDC < token): USDC/TOKEN = 10^(decimals−6) / priceRaw
     */
    private fun fetchTokenDexPriceVsUsdc(tokenAddr: String, decimals: Int, fee: Int): BigDecimal? {
        // fee 100 → tickSpacing 1; 500 → 10; 3000 → 60; 10000 → 200
        val tickSpacing = when (fee) { 100 -> 1; 500 -> 10; 3000 -> 60; 10000 -> 200; else -> 60 }

        // Ordenação determinística: currency0 < currency1 (comparação em minúsculas para evitar
        // erros com endereços em capitalização mista, ex: checksummed vs lowercase).
        val tokenIsC0 = tokenAddr.lowercase() < USDC_ADDRESS.lowercase()
        val (c0, c1)  = if (tokenIsC0) tokenAddr to USDC_ADDRESS else USDC_ADDRESS to tokenAddr

        val poolId    = Hash.sha3(buildPoolKeyBytes(c0, c1, fee, tickSpacing,
            "0x0000000000000000000000000000000000000000"))
        val poolIdHex = "0x" + poolId.joinToString("") { "%02x".format(it) }

        // Imprime o poolId para validação cruzada no Basescan / Uniswap Explorer.
        log.debug("[RADAR] poolId={} (token={}, fee={}, tickSpacing={})", poolIdHex, tokenAddr, fee, tickSpacing)

        val selector = Hash.sha3("getSlot0(bytes32)".toByteArray()).copyOf(4)
        val calldata = "0x" + (selector + poolId).joinToString("") { "%02x".format(it) }
        val tx       = Transaction.createEthCallTransaction(null, STATE_VIEW_ADDRESS, calldata)
        val response = web3j.ethCall(tx, DefaultBlockParameterName.LATEST).send()

        if (response.hasError()) {
            log.debug("[RADAR] poolId={} fee={} — erro RPC: {}", poolIdHex, fee, response.error.message)
            return null
        }
        val hex = response.value.removePrefix("0x")
        if (hex.length < 64) {
            // O StateView devolveu dados insuficientes — a pool provavelmente não existe.
            log.debug("[RADAR] poolId={} fee={} — resposta curta ({}B): pool não existe no StateView", poolIdHex, fee, hex.length / 2)
            return null
        }

        val resultBytes  = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val sqrtPriceX96 = BigInteger(1, resultBytes.copyOfRange(0, 32))
        if (sqrtPriceX96 == BigInteger.ZERO) {
            // Pool existe (slot0 respondeu) mas sqrtPrice=0 → ainda não foi inicializada.
            log.debug("[RADAR] poolId={} fee={} — sqrtPriceX96=0: pool existe mas não foi inicializada", poolIdHex, fee)
            return null
        }

        val sqrtRatio    = BigDecimal(sqrtPriceX96).divide(TWO_POW_96, 30, RoundingMode.HALF_UP)
        val priceRaw     = sqrtRatio.multiply(sqrtRatio).setScale(30, RoundingMode.HALF_UP)
        val decimalShift = BigDecimal.TEN.pow(decimals - 6)  // ex: 18−6 = 10^12

        return if (tokenIsC0)
            priceRaw.multiply(decimalShift).setScale(4, RoundingMode.HALF_UP)
        else if (priceRaw > BigDecimal.ZERO)
            decimalShift.divide(priceRaw, 4, RoundingMode.HALF_UP)
        else null
    }

    // ─── ABI helper ───────────────────────────────────────────────────────────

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
                .copyInto(buf, offset + 12)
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
        writeUint(fee.toLong(),        64)
        writeUint(tickSpacing.toLong(), 96)
        writeAddress(hooksAddress,    128)
        return buf
    }
}
