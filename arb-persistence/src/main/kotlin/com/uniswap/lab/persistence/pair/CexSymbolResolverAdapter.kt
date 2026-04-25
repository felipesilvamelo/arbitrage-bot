package com.uniswap.lab.persistence.pair

import com.uniswap.lab.domain.trade.CexSymbolResolver
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapter JPA do [CexSymbolResolver]. Lê `pair_cex_configs` e mantém um índice
 * em memória `(exchangeId, productId) → pairId` para lookups O(1) em loops
 * @Scheduled. Cache invalida-se a cada [refreshIntervalMs] (default 60s) —
 * onboarding de novo par não exige reinício.
 *
 * Chave do índice: ambas as partes em UPPERCASE para tolerar variações de
 * capitalização nos clientes CEX.
 */
@Component
class CexSymbolResolverAdapter(
    private val jpa: PairCexConfigJpaRepository,
    @Value("\${arbitrage.cex-symbol-resolver.refresh-interval-ms:60000}")
    private val refreshIntervalMs: Long,
) : CexSymbolResolver {

    private data class CacheSnapshot(
        val loadedAtMs: Long,
        val index: Map<Pair<String, String>, String>,
    )

    private val cache = AtomicReference<CacheSnapshot?>(null)

    @Transactional(readOnly = true)
    override fun resolvePairId(exchangeId: String, productId: String): String? {
        val key = exchangeId.uppercase() to productId.uppercase()
        return currentIndex()[key]
    }

    private fun currentIndex(): Map<Pair<String, String>, String> {
        val now = System.currentTimeMillis()
        val snap = cache.get()
        if (snap != null && (now - snap.loadedAtMs) < refreshIntervalMs) {
            return snap.index
        }
        val rebuilt = jpa.findAll().associate {
            (it.exchangeId.uppercase() to it.productId.uppercase()) to it.pairId
        }
        cache.set(CacheSnapshot(now, rebuilt))
        return rebuilt
    }
}
