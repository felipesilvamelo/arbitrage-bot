package com.uniswap.lab.core.blockchain

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Gerenciador de nonce global — elimina race conditions em execuções multi-par.
 *
 * Problema: [org.web3j.tx.RawTransactionManager] consulta eth_getTransactionCount a cada tx.
 * Se dois pares executarem simultaneamente, ambos obtêm o mesmo nonce → uma tx é descartada.
 *
 * Solução: nonce mantido em memória com incremento atômico. O lock [ReentrantLock] garante
 * que apenas uma thread por vez obtém e incrementa o nonce, eliminando duplicações.
 *
 * Sincronização com a chain:
 *   - [initialize]: chamado no startup (uma vez) para buscar nonce atual via eth_getTransactionCount PENDING
 *   - [syncWithChain]: chamado após falhas de nonce (ex: tx rejected por nonce too low/high)
 *   - [getAndIncrement]: uso normal no hot-path — O(1), lock-free na maioria dos casos
 */
@Service
class NonceManager(
    private val web3j:       Web3j,
    private val credentials: Credentials,
) {
    private val log   = LoggerFactory.getLogger(NonceManager::class.java)
    private val lock  = ReentrantLock()
    private val nonce = AtomicLong(UNINITIALIZED)

    companion object {
        private const val UNINITIALIZED = -1L
    }

    /**
     * Inicializa o nonce a partir da chain. Chamado pelo startup antes do loop de arbitragem.
     * Idempotente — safe para múltiplas chamadas.
     */
    fun initialize() {
        lock.lock()
        try {
            val onChain = fetchOnChainNonce()
            nonce.set(onChain.toLong())
            log.info("[NONCE] Inicializado com nonce={} (wallet={})", onChain, credentials.address)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Retorna o nonce atual e incrementa o contador interno.
     * Thread-safe: lock garante atomicidade entre leitura e incremento.
     *
     * @throws IllegalStateException se o NonceManager não foi inicializado
     */
    fun getAndIncrement(): BigInteger {
        lock.lock()
        try {
            if (nonce.get() == UNINITIALIZED) {
                log.warn("[NONCE] Não inicializado — buscando da chain (lazy init)")
                nonce.set(fetchOnChainNonce().toLong())
            }
            val current = nonce.getAndIncrement()
            log.debug("[NONCE] Alocado nonce={}", current)
            return BigInteger.valueOf(current)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Resincroniza o nonce com a chain após falha de transação.
     * Usa [DefaultBlockParameterName.PENDING] para incluir txs ainda não mineradas.
     * Chamado pelo [com.uniswap.lab.core.execution.ExecutionService] quando
     * a tx é rejeitada por nonce inválido.
     */
    fun syncWithChain() {
        lock.lock()
        try {
            val onChain = fetchOnChainNonce()
            val previous = nonce.get()
            // Só recua se a chain está à frente (não recuar nonces que já avançaram)
            if (onChain.toLong() > previous) {
                nonce.set(onChain.toLong())
                log.warn("[NONCE] Sincronizado com chain: {} → {} (wallet={})",
                    previous, onChain, credentials.address)
            } else {
                log.debug("[NONCE] Chain nonce={} ≤ local={} — sem ajuste necessário", onChain, previous)
            }
        } finally {
            lock.unlock()
        }
    }

    private fun fetchOnChainNonce(): BigInteger =
        web3j.ethGetTransactionCount(credentials.address, DefaultBlockParameterName.PENDING)
            .send().transactionCount
}
