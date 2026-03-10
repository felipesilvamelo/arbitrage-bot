package com.uniswap.lab.core.inventory

import com.uniswap.lab.core.blockchain.WalletManager
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicLong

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
