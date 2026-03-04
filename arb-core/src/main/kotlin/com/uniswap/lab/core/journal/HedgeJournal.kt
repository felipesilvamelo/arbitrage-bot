package com.uniswap.lab.core.journal

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Persiste a perna CEX de um hedge "em voo" para recuperação em caso de queda do processo.
 *
 * Ciclo de vida:
 *   1. [write] é chamado ANTES de placeMarketOrder (filled=false, clientOrderId gravado)
 *   2. [write] é chamado novamente após o fill com filled=true e cexOrderId preenchido
 *   3. [clear] é chamado quando o trade completa (sucesso ou reversão normal)
 *   4. Se o processo morrer entre (1) e (3), [read] retorna a entrada no próximo startup,
 *      permitindo que [HedgedExecutionService.reconcileOrphanedEntry] reverta a posição.
 *      - filled=false → consulta Coinbase por clientOrderId para detectar fills não persistidos
 *      - filled=true  → consulta Coinbase por cexOrderId (comportamento anterior)
 */
@Service
class HedgeJournal(
    @Value("\${hedge.journal.path:./hedge-journal.json}") private val path: String,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(HedgeJournal::class.java)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class JournalEntry(
        val clientOrderId: String,           // UUID local gerado antes da ordem
        val cexTradingProductId: String,
        val cexSide: String,
        val pair: String,
        val cexBaseDecimals: Int,
        val approximateSize: BigDecimal,     // tamanho enviado (referência para log/reversão)
        val filled: Boolean = false,
        val cexOrderId: String? = null,      // ID da Coinbase — disponível após fill
        val filledSize: BigDecimal = BigDecimal.ZERO,
        val avgFillPrice: BigDecimal = BigDecimal.ZERO,
        val timestamp: Long = System.currentTimeMillis(),
    )

    /** Serializa a entrada e grava atomicamente no disco. */
    fun write(entry: JournalEntry) {
        try {
            val json = objectMapper.writeValueAsBytes(entry)
            val file = Path.of(path)
            Files.write(file, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC)
            log.debug("[JOURNAL] Entrada gravada: clientOrderId={} filled={} pair={} side={}", entry.clientOrderId, entry.filled, entry.pair, entry.cexSide)
        } catch (e: Exception) {
            log.error("[JOURNAL] Falha ao gravar journal — risco de hedge órfão: {}", e.message, e)
        }
    }

    /** Lê e desserializa a entrada do journal. Retorna null se o arquivo não existir. */
    fun read(): JournalEntry? {
        val file = Path.of(path)
        if (!Files.exists(file)) return null
        return try {
            objectMapper.readValue(Files.readAllBytes(file), JournalEntry::class.java)
        } catch (e: Exception) {
            log.error("[JOURNAL] Falha ao ler journal: {}", e.message, e)
            null
        }
    }

    /** Remove o arquivo de journal (posição confirmada ou revertida). */
    fun clear() {
        try {
            Files.deleteIfExists(Path.of(path))
            log.debug("[JOURNAL] Journal limpo.")
        } catch (e: Exception) {
            log.warn("[JOURNAL] Falha ao limpar journal: {}", e.message)
        }
    }
}
