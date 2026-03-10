package com.uniswap.lab.core.engine

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.ArbitrageProfileConfig
import com.uniswap.lab.core.monitor.PriceFeed
import com.uniswap.lab.domain.models.PairConfig
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicLong

/**
 * Serviço de inventário para um par específico (LINK/USDC, cbETH/USDC, etc.).
 *
 * Responsabilidades:
 *  - Leitura de saldos do base token e do USDC via RPC
 *  - Cache atômico de saldos (lido pelo ArbEngine sem RPC no hot-path)
 *  - Cálculo do dynamic floor (spread mínimo para garantir lucro)
 *
 * Instanciado pelo [com.uniswap.lab.app.config.PairEngineConfig] — um por par ativo.
 * NÃO é um @Service Spring; gerenciado manualmente pelo factory.
 *
 * Thread-safety:
 *  - Saldo base: @Volatile (leitura única, atualizada pelo engine do par)
 *  - Saldo USDC: compartilhado via [SharedUsdcReserve] para evitar race condition
 *    entre engines que competem pelo mesmo USDC
 */
class PairInventoryService(
    val pair:            PairConfig,
    private val wallet:  WalletManager,
    private val priceFeed: PriceFeed,
    private val profileConfig: ArbitrageProfileConfig,
    private val sharedUsdc: SharedUsdcReserve,
) {
    private val log = LoggerFactory.getLogger("PairInventory[${pair.id}]")

    /** Cache atômico do saldo base (ex: LINK, cbETH) em unidades humanas. */
    @Volatile private var _cachedBase:  BigDecimal = BigDecimal.ZERO
    val cachedBaseBalance: BigDecimal get() = _cachedBase

    companion object {
        /** Spread mínimo absoluto — fallback quando tradeSizeUsd ≤ 0. */
        val MIN_SPREAD_PCT: BigDecimal = BigDecimal("0.0015")  // 0.15%
        private val WEI_PER_ETH = BigDecimal("1e18")
    }

    // ─── Balance reads ────────────────────────────────────────────────────────

    /**
     * Lê saldo atual de ETH nativo via RPC (necessário para verificação de gás).
     * Válido para qualquer par — gás é sempre ETH na Base.
     */
    fun getEthBalance(): BigDecimal {
        val raw = wallet.getEthBalanceRaw(wallet.walletAddress)
        return BigDecimal(raw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
    }

    /** Saldo atual de USDC do pool compartilhado (leitura sem RPC). */
    fun currentUsdcBalance(): BigDecimal = sharedUsdc.currentBalance()

    /**
     * Lê saldo atual do base token via RPC.
     * Lança exceção em caso de falha (para que withRetry possa fazer retry).
     */
    fun getBaseBalance(): BigDecimal {
        return if (pair.baseIsNativeEth) {
            val raw = wallet.getEthBalanceRaw(wallet.walletAddress)
            val eth = BigDecimal(raw).divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
            (eth - (pair.gasReserveEth)).max(BigDecimal.ZERO)
        } else {
            val raw = wallet.getErc20BalanceRaw(pair.baseToken.address, wallet.walletAddress)
            BigDecimal(raw).divide(
                BigDecimal.TEN.pow(pair.baseToken.decimals),
                pair.baseToken.decimals, RoundingMode.HALF_UP
            )
        }
    }

    /**
     * Lê saldo atual do USDC via RPC.
     * Delegado ao [SharedUsdcReserve] para sincronização entre engines.
     */
    fun getQuoteBalance(): BigDecimal = sharedUsdc.fetchFreshBalance(wallet)

    /**
     * Atualiza os caches de base token e USDC após cada trade ou no scheduler 60s.
     * Lança exceção em caso de falha.
     */
    fun refreshBalances(): InventorySnapshot? {
        return try {
            val base  = getBaseBalance()
            val usdc  = getQuoteBalance()
            val price = priceFeed.getLatestPrice()  // preço ETH/USDC para snapshot (pode ser null)

            _cachedBase = base
            sharedUsdc.update(usdc)

            log.debug("[REFRESH] {} base={}  USDC={}", pair.id,
                base.setScale(6, RoundingMode.HALF_UP),
                usdc.setScale(2, RoundingMode.HALF_UP))

            // InventorySnapshot usa "usdcBalance" por convenção — base token vai em ethBalance
            InventorySnapshot(
                ethBalance  = base,
                usdcBalance = usdc,
                cexPrice    = price ?: BigDecimal.ZERO,
            )
        } catch (ex: Exception) {
            log.warn("[REFRESH] Falha ao atualizar saldos (cache preservado): {}", ex.message)
            null
        }
    }

    // ─── USDC reservation (anti race-condition) ───────────────────────────────

    /**
     * Tenta reservar atomicamente [amount] USDC do pool compartilhado.
     *
     * Protege contra o caso onde dois engines (ex: LINK e cbETH) identificam
     * simultaneamente uma oportunidade de DEX_BUY e disputam o mesmo USDC.
     * O primeiro a chamar reserveUsdc() obtém o lock; o segundo recebe false.
     *
     * @return true se a reserva foi feita com sucesso; false se USDC insuficiente
     */
    fun reserveUsdc(amount: BigDecimal): Boolean = sharedUsdc.reserve(amount)

    /**
     * Libera [amount] USDC de volta ao pool compartilhado.
     * Deve ser chamado após falha no trade para que outros engines possam usar o USDC.
     */
    fun releaseUsdc(amount: BigDecimal) = sharedUsdc.release(amount)

    // ─── Dynamic floor ────────────────────────────────────────────────────────

    /**
     * Spread mínimo dinâmico que garante lucro real por trade.
     *
     *   dynamicFloor = (gasCostUsd + poolFeeUsd + minNetProfitUsd) / tradeSizeUsd
     *
     * @return [MIN_SPREAD_PCT] como fallback se tradeSizeUsd ≤ 0
     */
    fun calculateDynamicMinSpread(
        tradeSizeUsd:        BigDecimal,
        gasCostUsd:          BigDecimal,
        poolFeeUsd:          BigDecimal,
        cexFeeUsd:           BigDecimal = BigDecimal.ZERO,
        minNetProfitOverride: BigDecimal? = null,
    ): BigDecimal {
        if (tradeSizeUsd <= BigDecimal.ZERO) return MIN_SPREAD_PCT
        val minProfit = minNetProfitOverride ?: profileConfig.current().minNetProfitUsd
        return gasCostUsd.add(poolFeeUsd).add(cexFeeUsd).add(minProfit)
            .divide(tradeSizeUsd, 8, RoundingMode.CEILING)
    }

    fun getCurrentSettings() = profileConfig.current()
}

/**
 * Pool compartilhado de USDC entre todos os engines de pares ativos.
 *
 * Centraliza o controle de saldo USDC para evitar que múltiplos engines
 * (ex: LINK + cbETH) consumam mais USDC do que o disponível ao executar
 * DEX_BUY simultaneamente.
 *
 * Implementação:
 *  - Saldo armazenado em micro-USDC (×10^6) via AtomicLong para CAS atômico
 *  - Reserve: operação CAS — decrementa atomicamente ou rejeita
 *  - Release: incrementa atomicamente (devolve ao pool)
 *
 * Instanciado como @Bean singleton no [com.uniswap.lab.app.config.PairEngineConfig],
 * injetado em cada [PairInventoryService].
 */
class SharedUsdcReserve(
    private val usdcAddress: String = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
) {
    private val log = LoggerFactory.getLogger(SharedUsdcReserve::class.java)

    /** Saldo USDC em micro-USDC (1 USDC = 1_000_000 micro). Permite CAS atômico com Long. */
    private val balanceMicro = AtomicLong(0L)

    companion object {
        private const val MICRO_PER_USDC = 1_000_000L
    }

    /**
     * Tenta reservar [amount] USDC atomicamente.
     * Usa compare-and-set em loop — nunca bloqueia (lock-free).
     *
     * @return true se reserva bem-sucedida; false se saldo insuficiente
     */
    fun reserve(amount: BigDecimal): Boolean {
        val amountMicro = amount.multiply(BigDecimal(MICRO_PER_USDC))
            .setScale(0, RoundingMode.UP).toLong()
        while (true) {
            val current = balanceMicro.get()
            if (current < amountMicro) {
                log.debug("[USDC_RESERVE] Insuficiente — disp={} USDC  requer={} USDC",
                    current.toBigDecimal().divide(BigDecimal(MICRO_PER_USDC), 2, RoundingMode.HALF_UP),
                    amount.setScale(2, RoundingMode.HALF_UP))
                return false
            }
            if (balanceMicro.compareAndSet(current, current - amountMicro)) {
                log.debug("[USDC_RESERVE] Reservado {} USDC  restante={} USDC",
                    amount.setScale(2, RoundingMode.HALF_UP),
                    (current - amountMicro).toBigDecimal()
                        .divide(BigDecimal(MICRO_PER_USDC), 2, RoundingMode.HALF_UP))
                return true
            }
            // CAS falhou: outro thread modificou o saldo — retry
        }
    }

    /** Devolve [amount] USDC ao pool compartilhado. */
    fun release(amount: BigDecimal) {
        // RoundingMode.UP: consistente com reserve() — evita acúmulo de micro-USDC "pendurado"
        val amountMicro = amount.multiply(BigDecimal(MICRO_PER_USDC))
            .setScale(0, RoundingMode.UP).toLong()
        balanceMicro.addAndGet(amountMicro)
    }

    /** Atualiza o saldo com valor fresco lido via RPC. Chamado após cada refresh. */
    fun update(usdc: BigDecimal) {
        val micro = usdc.multiply(BigDecimal(MICRO_PER_USDC))
            .setScale(0, RoundingMode.HALF_UP).toLong()
        balanceMicro.set(micro)
    }

    /** Lê saldo atual em USDC (human). */
    fun currentBalance(): BigDecimal =
        balanceMicro.get().toBigDecimal().divide(BigDecimal(MICRO_PER_USDC), 6, RoundingMode.HALF_UP)

    /** Lê saldo fresco via RPC e atualiza o cache. */
    fun fetchFreshBalance(wallet: WalletManager): BigDecimal {
        val raw = wallet.getErc20BalanceRaw(usdcAddress, wallet.walletAddress)
        val usdc = BigDecimal(raw).divide(BigDecimal(MICRO_PER_USDC), 6, RoundingMode.HALF_UP)
        update(usdc)
        return usdc
    }
}
