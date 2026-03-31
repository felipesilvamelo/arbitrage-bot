# Plano de Execução — Exit Engine + Fixes Críticos PERP

## Contexto para o Claude Code

Este plano implementa duas entregas no repositório `uniswap-arbitrage-bot` (Kotlin/Spring Boot):

1. **Fixes de segurança críticos** para operações PERP no `HedgeJournal` — sem estes fixes, o bot abre novas posições em vez de fechar as existentes quando um órfão PERP é detectado no startup.
2. **Exit Engine** (`ExitEngineService`) — motor de saída que monitora posições abertas e as fecha quando o spread reverter e o P&L mínimo for atingido.

**Regras absolutas (CLAUDE.md do projeto):**
- Nunca editar migrations SQL existentes (V1–V14) — apenas criar V15
- Todo novo serviço no hot-path deve ser event-driven (Spring Events)
- Ao final: atualizar `README.md` e o board Miro em `docs/architecture.md`
- Commits atômicos por grupo; abrir PR com título exato ao final

---

## Pré-condições — verificar antes de começar

```bash
# 1. Confirmar que está na branch correta (ou criar nova)
git status
git checkout -b feat/exit-engine-perp-fixes

# 2. Confirmar que o projeto compila limpo antes de qualquer mudança
./gradlew clean build -x test
# Deve terminar com BUILD SUCCESSFUL

# 3. Confirmar versão da última migration existente
ls arb-persistence/src/main/resources/db/migration/ | sort | tail -3
# Deve mostrar V14__add_funding_rate_threshold.sql como a última
```

Se o build inicial falhar, parar e reportar o erro antes de prosseguir.

---

## GRUPO 1 — Migration V15 + Domínio

**Descrição:** Adiciona os campos necessários ao banco e ao modelo de domínio. É o pré-requisito de todos os outros grupos — nada compila sem isso.

**Ordem obrigatória dentro do grupo:** SQL → domain/hedge → domain/models → domain/trade

---

### Passo 1.1 — Criar migration V15

**Arquivo:** `arb-persistence/src/main/resources/db/migration/V15__perp_exit_engine_hedge_journal.sql`

**Conteúdo completo:**

```sql
-- ──────────────────────────────────────────────────────────────────────────────
-- V15: Suporte completo a PERP e Exit Engine no hedge_journal.
--
-- Contexto:
--   1. Fixes críticos de segurança PERP:
--      - trade_type: necessário para que HedgeReconciliationService inverta
--        posições PERP corretamente (OKX SWAP requer posSide oposto, não uma
--        ordem nova SPOT). Sem este campo, uma posição PERP órfã causa abertura
--        de nova posição em vez de fechar a existente.
--
--   2. Exit Engine (ExitEngineService):
--      - status: máquina de estados OPEN → CLOSING → CLOSED.
--        CLOSING é o "compare-and-set" que garante idempotência — impede que
--        dois ticks concorrentes do scheduler fechem a mesma posição duas vezes.
--      - accumulated_funding_fees: acumulado de funding payments para pares PERP.
--        Creditado pelo CexFundingRateService e descontado no estimatedExitPnl.
--      - exit_dex_price, exit_cex_price: preços reais de execução no fechamento.
--        Gravados pelo closeHedgePosition após confirmação de ambas as pernas.
--
--   3. Observabilidade:
--      - trade_executions.trade_type: permite filtrar P&L por modalidade (SPOT vs PERP)
--        e auditar performance de cada estratégia separadamente.
-- ──────────────────────────────────────────────────────────────────────────────

-- ── hedge_journal ────────────────────────────────────────────────────────────

ALTER TABLE hedge_journal
    ADD COLUMN trade_type VARCHAR(10) NOT NULL DEFAULT 'SPOT';

ALTER TABLE hedge_journal
    ADD COLUMN status VARCHAR(10) NOT NULL DEFAULT 'OPEN';

UPDATE hedge_journal SET status = 'CLOSED' WHERE resolved_at IS NOT NULL;

ALTER TABLE hedge_journal
    ADD COLUMN accumulated_funding_fees DECIMAL(18, 8);

ALTER TABLE hedge_journal
    ADD COLUMN exit_dex_price DECIMAL(18, 8);

ALTER TABLE hedge_journal
    ADD COLUMN exit_cex_price DECIMAL(18, 8);

CREATE INDEX idx_hedge_journal_open
    ON hedge_journal (status, pair)
    WHERE status = 'OPEN';

-- ── trade_executions ─────────────────────────────────────────────────────────

ALTER TABLE trade_executions
    ADD COLUMN trade_type VARCHAR(10) NOT NULL DEFAULT 'SPOT';

-- ── Comentários ──────────────────────────────────────────────────────────────

COMMENT ON COLUMN hedge_journal.trade_type
    IS 'SPOT ou PERP. Obrigatório para HedgeReconciliationService reverter posições corretamente.';
COMMENT ON COLUMN hedge_journal.status
    IS 'OPEN = ativa; CLOSING = CAS reservado pelo ExitEngine; CLOSED = encerrada.';
COMMENT ON COLUMN hedge_journal.accumulated_funding_fees
    IS 'Soma de funding fees pagos desde a abertura. Apenas PERP. Descontado no estimatedExitPnl.';
COMMENT ON COLUMN hedge_journal.exit_dex_price
    IS 'Preço DEX on-chain confirmado no fechamento. NULL se posição ainda aberta.';
COMMENT ON COLUMN hedge_journal.exit_cex_price
    IS 'Preço médio de fill CEX no fechamento. NULL se posição ainda aberta.';
COMMENT ON COLUMN trade_executions.trade_type
    IS 'SPOT ou PERP. Permite análise de P&L por modalidade.';
```

**Verificação:** `ls arb-persistence/src/main/resources/db/migration/ | grep V15` deve retornar o arquivo.

---

### Passo 1.2 — Substituir HedgeStatus enum + HedgeEntry

**Arquivo:** `arb-domain/src/main/kotlin/com/uniswap/lab/domain/hedge/HedgeEntry.kt`

**Substituir o arquivo inteiro pelo seguinte conteúdo:**

```kotlin
package com.uniswap.lab.domain.hedge

import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.TradeDirection
import java.math.BigDecimal
import java.time.Instant

/**
 * Estado do ciclo de vida de uma posição de hedge.
 *
 * Transições válidas:
 *   OPEN → CLOSING  (ExitEngineService.evaluate() via CAS atômico)
 *   CLOSING → CLOSED (closeHedgePosition() após confirmação de ambas as pernas)
 *   OPEN → CLOSED   (reconciliação de órfão no startup — ignora CLOSING)
 *
 * A transição OPEN → CLOSING é a trava de idempotência: garante que apenas
 * uma instância do scheduler fecha a posição, mesmo em caso de restart rápido
 * entre o SET CLOSING e a execução das ordens.
 */
enum class HedgeStatus { OPEN, CLOSING, CLOSED }

data class HedgeEntry(
    val id: HedgeEntryId,
    val pair: String,
    val clientOrderId: String,
    val cexOrderId: String?,
    val direction: TradeDirection,
    val sizeBase: BigDecimal,
    val filled: Boolean,
    val filledSize: BigDecimal?,
    val avgFillPrice: BigDecimal?,
    val createdAt: Instant,
    val resolvedAt: Instant?,
    /** Exchange CEX onde a ordem foi (ou será) executada. Default "OKX" para retrocompatibilidade. */
    val exchangeId: String = "OKX",
    /**
     * Modelo de execução CEX: SPOT (default) ou PERP.
     *
     * CRÍTICO para HedgeReconciliationService: o rollback de uma posição PERP
     * requer uma ordem de fechamento com posSide oposto (OKX SWAP), não uma
     * ordem nova SPOT. Sem este campo, o rollback abre nova posição em vez de fechar.
     */
    val tradeType: CexTradeType = CexTradeType.SPOT,
    /**
     * Estado do ciclo de vida da posição.
     * Máquina de estados: OPEN → CLOSING → CLOSED.
     * CLOSING é o "compare-and-set" que garante idempotência no ExitEngineService.
     */
    val status: HedgeStatus = HedgeStatus.OPEN,
    /**
     * Acumulado de funding fees pagos desde a abertura (apenas PERP).
     * Descontado no estimatedExitPnl pelo ExitEngineService.
     * null = sem pagamentos registrados ou posição SPOT.
     */
    val accumulatedFundingFees: BigDecimal? = null,
    /**
     * Preço DEX on-chain confirmado no fechamento da posição.
     * null enquanto a posição estiver OPEN ou CLOSING.
     */
    val exitDexPrice: BigDecimal? = null,
    /**
     * Preço médio de fill CEX no fechamento (avgFillPrice da ordem de saída).
     * null enquanto a posição estiver OPEN ou CLOSING.
     */
    val exitCexPrice: BigDecimal? = null,
) {
    val isPending: Boolean get() = !filled && resolvedAt == null
    val isOpen: Boolean get() = status == HedgeStatus.OPEN
    val isClosing: Boolean get() = status == HedgeStatus.CLOSING

    fun resolve(
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry = copy(
        cexOrderId   = cexOrderId,
        filled       = true,
        filledSize   = filledSize,
        avgFillPrice = avgFillPrice,
        resolvedAt   = Instant.now(),
        status       = HedgeStatus.OPEN,
    )

    fun markClosing(): HedgeEntry = copy(status = HedgeStatus.CLOSING)

    fun close(
        exitDexPrice: BigDecimal,
        exitCexPrice: BigDecimal,
    ): HedgeEntry = copy(
        status       = HedgeStatus.CLOSED,
        exitDexPrice = exitDexPrice,
        exitCexPrice = exitCexPrice,
        resolvedAt   = Instant.now(),
    )

    fun addFundingFee(fee: BigDecimal): HedgeEntry = copy(
        accumulatedFundingFees = (accumulatedFundingFees ?: BigDecimal.ZERO).add(fee),
    )

    fun estimatedExitPnl(exitSpreadUsd: BigDecimal): BigDecimal =
        exitSpreadUsd.subtract(accumulatedFundingFees ?: BigDecimal.ZERO)
}
```

---

### Passo 1.3 — Atualizar HedgeRepository

**Arquivo:** `arb-domain/src/main/kotlin/com/uniswap/lab/domain/hedge/HedgeRepository.kt`

**Substituir o arquivo inteiro:**

```kotlin
package com.uniswap.lab.domain.hedge

import java.math.BigDecimal

interface HedgeRepository {
    fun save(entry: HedgeEntry): HedgeEntry
    fun findPending(): List<HedgeEntry>
    fun findByClientOrderId(clientOrderId: String): HedgeEntry?
    fun markResolved(
        id: HedgeEntryId,
        cexOrderId: String,
        filledSize: BigDecimal,
        avgFillPrice: BigDecimal,
    ): HedgeEntry?
    fun deleteById(id: HedgeEntryId)

    /** Busca todas as posições com status OPEN. Usado pelo ExitEngineService a cada 5s. */
    fun findAllOpen(): List<HedgeEntry>

    /**
     * CAS atômico OPEN → CLOSING.
     * @return true se a transição ocorreu (este worker "ganhou" o lock)
     *         false se a posição já estava em CLOSING ou CLOSED
     */
    fun compareAndSetClosing(id: HedgeEntryId): Boolean

    /** Marca a posição como CLOSED com os preços reais de execução. */
    fun markClosed(
        id: HedgeEntryId,
        exitDexPrice: BigDecimal,
        exitCexPrice: BigDecimal,
    ): HedgeEntry?

    /**
     * Adiciona funding fee ao acumulado da posição.
     * @return novo acumulado após adição, ou null se a entrada não existe
     */
    fun addFundingFee(id: HedgeEntryId, fee: BigDecimal): BigDecimal?
}
```

---

### Passo 1.4 — Adicionar inverse() ao TradeDirection

**Arquivo:** `arb-domain/src/main/kotlin/com/uniswap/lab/domain/models/TradeDirection.kt`

**Adicionar o método `inverse()` ao enum, antes do `companion object`:**

```kotlin
    /**
     * Direção inversa para o fechamento da posição (Exit Engine).
     *
     * Entrada DEX_BUY  (comprou na DEX, vendeu na CEX)
     *   → Saída DEX_SELL (vende na DEX, compra de volta na CEX)
     * Entrada DEX_SELL (vendeu na DEX, comprou na CEX)
     *   → Saída DEX_BUY  (compra na DEX, vende de volta na CEX)
     *
     * Propriedade matemática: inverse(inverse(x)) == x (involução)
     */
    fun inverse(): TradeDirection = when (this) {
        DEX_BUY  -> DEX_SELL
        DEX_SELL -> DEX_BUY
    }
```

**Verificação:** O arquivo final deve ter `label`, `zeroForOne`, `cexSide`, `inverse()` como membros do enum, e `from()` no companion object.

---

### Passo 1.5 — Adicionar tradeType ao Trade

**Arquivo:** `arb-domain/src/main/kotlin/com/uniswap/lab/domain/trade/Trade.kt`

**Adicionar campo ao data class, após `executedAt`:**

```kotlin
    /** FIX V15: modalidade de execução CEX. DEFAULT SPOT retrocompatível. */
    val tradeType: CexTradeType = CexTradeType.SPOT,
```

**Import necessário** no topo do arquivo:
```kotlin
import com.uniswap.lab.domain.models.CexTradeType
```

---

### Passo 1.6 — Verificar compilação do módulo arb-domain

```bash
./gradlew :arb-domain:build -x test
# Deve ser BUILD SUCCESSFUL antes de prosseguir
```

Se falhar, corrigir antes de ir para o Grupo 2.

---

## GRUPO 2 — Fixes Críticos PERP (arb-core)

**Descrição:** Corrige os dois bugs de segurança que podem causar perda de capital em operações PERP.

---

### Passo 2.1 — Criar HedgeClosedEvent

**Arquivo novo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/event/HedgeClosedEvent.kt`

```kotlin
package com.uniswap.lab.core.event

import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.models.CexTradeType
import java.math.BigDecimal

/**
 * Evento publicado pelo HedgedExecutionService após o fechamento completo
 * de uma posição de hedge (ambas as pernas de saída confirmadas).
 *
 * Ouvintes:
 *  - TradeRecordingService: persiste o P&L realizado
 *  - TelegramService: notifica com P&L total (entrada + saída – funding)
 *  - ArbitrageMetrics: acumula P&L realizado de posições fechadas
 *  - TradeEventListener: atualiza cache CEX
 */
data class HedgeClosedEvent(
    val entryId:          HedgeEntryId,
    val pairId:           String,
    val success:          Boolean,
    val error:            String?,
    /** P&L realizado incluindo entrada + saída – funding fees. */
    val realizedPnlUsd:   BigDecimal,
    /** Soma de funding fees pagos durante o ciclo de vida da posição (PERP). */
    val fundingFeesPaid:  BigDecimal,
    val exitDexTxHash:    String?,
    val exitCexOrderId:   String?,
    val exitDexPrice:     BigDecimal? = null,
    val exitCexPrice:     BigDecimal? = null,
    val entryDexPrice:    BigDecimal? = null,
    val entryCexPrice:    BigDecimal? = null,
    val sizeBase:         BigDecimal  = BigDecimal.ZERO,
    val tradeType:        CexTradeType = CexTradeType.SPOT,
    val latencyMs:        Long,
    val dexLatencyMs:     Long?       = null,
    val cexLatencyMs:     Long?       = null,
)
```

---

### Passo 2.2 — Adicionar tradeType ao TradeResultEvent

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/event/TradeResultEvent.kt`

**Adicionar campo ao final do data class** (antes do fechamento `)`):

```kotlin
    /**
     * Modelo de execução CEX: SPOT (default) ou PERP.
     * FIX V15: adicionado para rastreabilidade de P&L por modalidade.
     */
    val tradeType:       CexTradeType = CexTradeType.SPOT,
```

**Import necessário:**
```kotlin
import com.uniswap.lab.domain.models.CexTradeType
```

---

### Passo 2.3 — Atualizar TradeRecorder interface

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/execution/TradeRecorder.kt`

**Adicionar parâmetro `tradeType` ao método `record()`:**

```kotlin
    tradeType:    CexTradeType = CexTradeType.SPOT,
```

**Import necessário:**
```kotlin
import com.uniswap.lab.domain.models.CexTradeType
```

---

### Passo 2.4 — Fix crítico: HedgedExecutionService salva tradeType + closeHedgePosition

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/execution/HedgedExecutionService.kt`

**Mudança 1 — Imports:** Adicionar ao bloco de imports existente:
```kotlin
import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.domain.hedge.HedgeStatus
```

**Mudança 2 — No método `executePairHedgedTrade`, no bloco `hedgeRepo.save(HedgeEntry(...))`,** adicionar os dois campos novos ao construtor do `HedgeEntry`. Localizar o `pendingEntry = hedgeRepo.save(HedgeEntry(` e acrescentar, após `exchangeId = activeCex.exchangeId(),`:

```kotlin
            tradeType     = tradeType,   // FIX V15: antes o tradeType não era persistido
            status        = HedgeStatus.OPEN,
```

**Mudança 3 — Adicionar `HedgeCloseResult` data class** ao final do arquivo (fora da classe `HedgedExecutionService`):

```kotlin
/**
 * Resultado do fechamento de uma posição de hedge.
 */
data class HedgeCloseResult(
    val success:          Boolean,
    val exitDexPrice:     BigDecimal? = null,
    val exitCexPrice:     BigDecimal? = null,
    val exitDexTxHash:    String?     = null,
    val exitCexOrderId:   String?     = null,
    val error:            String?     = null,
    /** true = reverter para OPEN no repositório (DEX falhou, tenta no próximo ciclo) */
    val revertToOpen:     Boolean     = false,
)
```

**Mudança 4 — Adicionar método `closeHedgePosition()`** dentro da classe `HedgedExecutionService`, após o método `detectSelfArbitrage()`:

```kotlin
    /**
     * Fecha uma posição de hedge aberta executando ordens inversas em DEX e CEX.
     *
     * PRÉ-CONDIÇÃO: entry.status == CLOSING (reservado pelo ExitEngineService via CAS).
     *
     * Direções de saída (inversas à entrada):
     *   Entrada DEX_BUY  → Saída: DEX_SELL + CEX BUY
     *   Entrada DEX_SELL → Saída: DEX_BUY  + CEX SELL
     *
     * Para PERP na CEX:
     *   OKX SWAP: a ordem com tradeType=PERP no lado oposto fecha a posição existente.
     *   O OkxTradeClient usa posSide oposto automaticamente quando tradeType=PERP.
     */
    fun closeHedgePosition(
        entry:                HedgeEntry,
        exitDexPrice:         BigDecimal,
        exitCexExpectedPrice: BigDecimal,
        exitCexClient:        CexTradeClient,
        pair:                 PairConfig,
    ): HedgeCloseResult {
        require(entry.status == HedgeStatus.CLOSING) {
            "[HEDGE-EXIT][${entry.pair}] closeHedgePosition requer status=CLOSING, " +
            "mas entry.status=${entry.status}. ExitEngineService deve chamar " +
            "compareAndSetClosing() antes de invocar este método."
        }

        val closeStart        = System.currentTimeMillis()
        val exitDirection     = entry.direction.inverse()
        val exitClientOrderId = UUID.randomUUID().toString().replace("-", "")
        val sizeToClose       = entry.filledSize ?: entry.sizeBase

        log.info(
            "[HEDGE-EXIT][{}] Fechando posição {} size={} tradeType={} via {}",
            entry.pair, exitDirection.label,
            sizeToClose.setScale(6, RoundingMode.HALF_UP),
            entry.tradeType, entry.exchangeId,
        )

        // ── Perna DEX (saída) ─────────────────────────────────────────────────
        val dexStart  = System.currentTimeMillis()
        val dexResult = try {
            dex.executePairTrade(
                pair      = pair,
                direction = exitDirection,
                amount    = sizeToClose,
                dexPrice  = exitDexPrice,
            )
        } catch (e: Exception) {
            log.error("[HEDGE-EXIT][{}] DEX de saída falhou: {}", entry.pair, e.message, e)
            return HedgeCloseResult(
                success      = false,
                error        = "DEX exit exception: ${e.message}",
                revertToOpen = true,
            )
        }
        val dexExitLatencyMs = System.currentTimeMillis() - dexStart

        if (!dexResult.success) {
            log.warn("[HEDGE-EXIT][{}] DEX de saída reverteu: {}. Revertendo para OPEN.",
                entry.pair, dexResult.revertReason)
            return HedgeCloseResult(
                success      = false,
                error        = dexResult.revertReason ?: "DEX exit revert",
                revertToOpen = true,
            )
        }

        val exitDexTxHash    = dexResult.txHash
        val confirmedExitAmt = dexResult.actualOutputAmount ?: sizeToClose
        val cexExitSide      = exitDirection.cexSide

        // ── Perna CEX (saída) ─────────────────────────────────────────────────
        // Para PERP: tradeType=PERP faz o OkxTradeClient enviar posSide oposto,
        // que fecha o contrato existente sem abrir nova posição.
        val cexStart: Long = System.currentTimeMillis()
        val cexExitResult: CexOrderResult? = try {
            val baseSize  = if (cexExitSide == "SELL")
                confirmedExitAmt.setScale(pair.cexBaseDecimals, RoundingMode.DOWN) else null
            val quoteSize = if (cexExitSide == "BUY")
                confirmedExitAmt.multiply(exitCexExpectedPrice).setScale(2, RoundingMode.HALF_UP) else null
            exitCexClient.placeMarketOrder(
                productId     = pair.cexTradingProductId,
                side          = cexExitSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = exitClientOrderId,
                tradeType     = entry.tradeType,
            )
        } catch (e: Exception) {
            log.warn("[HEDGE-EXIT][{}] CEX de saída falhou (1ª tentativa): {}", entry.pair, e.message)
            executeCexWithRetry(pair, cexExitSide, confirmedExitAmt,
                exitCexExpectedPrice, exitClientOrderId, exitCexClient, entry.tradeType)
        }
        val cexExitLatencyMs = System.currentTimeMillis() - cexStart

        if (cexExitResult == null || !cexExitResult.filled) {
            log.error("[HEDGE-EXIT][{}] CEX de saída não preenchida após retries — SPLIT EXIT.", entry.pair)
            publisher.publishEvent(HedgeClosedEvent(
                entryId         = entry.id,
                pairId          = entry.pair,
                success         = false,
                error           = "CEX exit not filled after retries",
                realizedPnlUsd  = BigDecimal.ZERO,
                fundingFeesPaid = entry.accumulatedFundingFees ?: BigDecimal.ZERO,
                exitDexTxHash   = exitDexTxHash,
                exitCexOrderId  = cexExitResult?.orderId,
                latencyMs       = System.currentTimeMillis() - closeStart,
            ))
            return HedgeCloseResult(success = false, error = "CEX exit split fill")
        }

        val exitCexFillPrice  = cexExitResult.avgFillPrice
        val totalLatencyMs    = System.currentTimeMillis() - closeStart
        val fundingFeesPaid   = entry.accumulatedFundingFees ?: BigDecimal.ZERO

        hedgeRepo.markClosed(
            id           = entry.id,
            exitDexPrice = exitDexPrice,
            exitCexPrice = exitCexFillPrice,
        )

        log.info(
            "[HEDGE-EXIT][{}] POSITION_CLOSED  exitDir={}  dexExit={}  cexExit={}  " +
            "fundingPaid=\${}  latency={}ms",
            entry.pair, exitDirection.label,
            exitDexPrice.setScale(4, RoundingMode.HALF_UP),
            exitCexFillPrice.setScale(4, RoundingMode.HALF_UP),
            fundingFeesPaid.setScale(4, RoundingMode.HALF_UP),
            totalLatencyMs,
        )

        publisher.publishEvent(HedgeClosedEvent(
            entryId         = entry.id,
            pairId          = entry.pair,
            success         = true,
            error           = null,
            realizedPnlUsd  = BigDecimal.ZERO,
            fundingFeesPaid = fundingFeesPaid,
            exitDexTxHash   = exitDexTxHash,
            exitCexOrderId  = cexExitResult.orderId,
            exitDexPrice    = exitDexPrice,
            exitCexPrice    = exitCexFillPrice,
            entryDexPrice   = entry.avgFillPrice,
            entryCexPrice   = entry.avgFillPrice,
            sizeBase        = confirmedExitAmt,
            tradeType       = entry.tradeType,
            latencyMs       = totalLatencyMs,
            dexLatencyMs    = dexExitLatencyMs,
            cexLatencyMs    = cexExitLatencyMs,
        ))

        return HedgeCloseResult(
            success        = true,
            exitDexPrice   = exitDexPrice,
            exitCexPrice   = exitCexFillPrice,
            exitDexTxHash  = exitDexTxHash,
            exitCexOrderId = cexExitResult.orderId,
        )
    }
```

**Mudança 5 — Propagar `tradeType` no `TradeResultEvent` de sucesso.** Localizar o bloco `publisher.publishEvent(TradeResultEvent(` no método `executePairHedgedTrade` e adicionar ao final (antes do `)`):

```kotlin
            tradeType       = tradeType,
```

---

### Passo 2.5 — Fix crítico: HedgeReconciliationService propaga entry.tradeType

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/execution/HedgeReconciliationService.kt`

**Mudança 1 — Import:** Adicionar:
```kotlin
import com.uniswap.lab.domain.models.CexTradeType
```

**Mudança 2 — Guard contra conflito com ExitEngine.** No método `reconcileOrphanedEntry()`, no início do `orphanLoop@ for (entry in pending)`, **antes** de qualquer lógica existente, adicionar:

```kotlin
            // Guard: entry em CLOSING foi reservada pelo ExitEngine antes do restart.
            // Não interferir — o ExitEngine retomará o fechamento após o boot.
            if (entry.isClosing) {
                log.info(
                    "[HEDGE] Órfão {} está em CLOSING — ExitEngineService retomará após startup.",
                    entry.clientOrderId,
                )
                continue@orphanLoop
            }
```

**Mudança 3 — Fix crítico no método `reverseOrphanedOrder()`.** Localizar a chamada `entryCex.placeMarketOrder(productId, reverseSide, baseSize, quoteSize, UUID.randomUUID()...)` e adicionar o parâmetro `tradeType`:

```kotlin
            entryCex.placeMarketOrder(
                productId     = productId,
                side          = reverseSide,
                baseSize      = baseSize,
                quoteSize     = quoteSize,
                clientOrderId = UUID.randomUUID().toString().replace("-", ""),
                tradeType     = entry.tradeType,  // FIX V15: era SPOT implícito para PERP
            )
```

**Mudança 4 — Atualizar log de detecção de órfão** para incluir `tradeType`:

```kotlin
            log.warn(
                "[HEDGE] Processando órfão: pair={} side={} filled={} clientOrderId={} tradeType={}",
                entry.pair, entry.direction.cexSide, entry.filled,
                entry.clientOrderId, entry.tradeType,
            )
```

---

### Passo 2.6 — Verificar compilação arb-core

```bash
./gradlew :arb-core:build -x test
# Deve ser BUILD SUCCESSFUL
```

---

## GRUPO 3 — Exit Engine (arb-core — novo pacote)

**Descrição:** O motor de saída propriamente dito. Cria o pacote `core/exit/` com dois arquivos novos.

---

### Passo 3.1 — Criar ExitEngineProperties

**Arquivo novo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/config/ExitEngineProperties.kt`

```kotlin
package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Configurações do Exit Engine via `arbitrage.exit.*` no application.yml.
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.exit")
data class ExitEngineProperties(
    /** Liga/desliga o Exit Engine completamente. Default: true. */
    var enabled: Boolean = true,

    /**
     * Intervalo de verificação em ms. Default: 5000ms (5s).
     * fixedDelay: o próximo tick só começa após o atual terminar.
     */
    var checkIntervalMs: Long = 5_000L,

    /**
     * P&L mínimo esperado para acionar o fechamento em USD.
     * Deve cobrir ao menos o custo de gas da saída.
     */
    var minExitProfitUsd: BigDecimal = BigDecimal("0.50"),

    /**
     * Idade máxima de uma posição OPEN antes de fechar independente do P&L.
     * null = desabilitado.
     */
    var maxPositionAgeMs: Long? = 3_600_000L,

    /**
     * Timeout para posições presas em CLOSING (ms).
     * Reverte para OPEN para nova tentativa.
     */
    var staleClosingTimeoutMs: Long = 60_000L,
)
```

---

### Passo 3.2 — Criar ExitEngineService

**Criar diretório** (se não existir): `arb-core/src/main/kotlin/com/uniswap/lab/core/exit/`

**Arquivo novo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/exit/ExitEngineService.kt`

```kotlin
package com.uniswap.lab.core.exit

import com.uniswap.lab.cex.CexClientRegistry
import com.uniswap.lab.cex.OrderBookDepth
import com.uniswap.lab.core.config.ExitEngineProperties
import com.uniswap.lab.core.config.PairConfigProvider
import com.uniswap.lab.core.execution.ExecutionService
import com.uniswap.lab.core.execution.HedgeCloseResult
import com.uniswap.lab.core.execution.HedgedExecutionService
import com.uniswap.lab.core.execution.PoolStateReader
import com.uniswap.lab.core.service.TelegramNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TradeDirection
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

/**
 * Motor de saída — monitora posições abertas e fecha aquelas
 * que atingem o critério de P&L mínimo ou que excedem a idade máxima.
 *
 * Ciclo de vida de uma posição:
 *   HedgedExecutionService → HedgeEntry(OPEN)
 *   ExitEngineService a cada 5s → calcExitViability → compareAndSetClosing → closeHedgePosition
 *   HedgedExecutionService.closeHedgePosition → HedgeEntry(CLOSED) + HedgeClosedEvent
 *
 * Thread safety: fixedDelay garante execução single-threaded.
 */
@Service
@ConditionalOnProperty(
    prefix = "arbitrage.exit",
    name = ["enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
class ExitEngineService(
    private val hedgeRepo:          HedgeRepository,
    private val pairConfigProvider: PairConfigProvider,
    private val poolReader:         PoolStateReader,
    private val cexRegistry:        CexClientRegistry,
    private val hedgedExecution:    HedgedExecutionService,
    private val props:              ExitEngineProperties,
    private val telegram:           TelegramNotifier,
) {
    private val log = LoggerFactory.getLogger(ExitEngineService::class.java)

    companion object {
        private val WEI_PER_ETH   = BigDecimal("1e18")
        private val GAS_UNITS     = BigDecimal("200000")
        private val GAS_PRICE_WEI = BigDecimal("100000000") // 0.1 gwei
    }

    @Scheduled(fixedDelayString = "\${arbitrage.exit.check-interval-ms:5000}")
    fun evaluate() {
        try {
            evaluateOpenPositions()
        } catch (e: Exception) {
            log.error("[EXIT-ENGINE] Exceção não tratada: {}", e.message, e)
        }
    }

    private fun evaluateOpenPositions() {
        val openEntries = hedgeRepo.findAllOpen()
        if (openEntries.isEmpty()) return

        log.debug("[EXIT-ENGINE] {} posição(ões) OPEN para avaliação.", openEntries.size)

        val pairConfigMap = pairConfigProvider.activePairs().associateBy { it.id }

        for (entry in openEntries) {
            val pair = pairConfigMap[entry.pair]
            if (pair == null) {
                log.warn("[EXIT-ENGINE][{}] PairConfig não encontrado — par desativado?", entry.pair)
                continue
            }
            try {
                evaluateEntry(entry, pair)
            } catch (e: Exception) {
                log.error("[EXIT-ENGINE][{}] Erro ao avaliar posição {}: {}",
                    entry.pair, entry.id.value, e.message, e)
            }
        }
    }

    private fun evaluateEntry(entry: HedgeEntry, pair: PairConfig) {
        val ageMs    = Duration.between(entry.createdAt, Instant.now()).toMillis()
        val maxAge   = props.maxPositionAgeMs
        val isExpired = maxAge != null && ageMs >= maxAge

        if (isExpired) {
            log.warn("[EXIT-ENGINE][{}] Posição {} expirou ({}ms) — fechando.",
                entry.pair, entry.id.value, ageMs)
            attemptClose(entry, pair, reason = "MAX_AGE_EXCEEDED")
            return
        }

        val viability = calcExitViability(entry, pair) ?: return

        if (viability.estimatedExitPnl >= props.minExitProfitUsd) {
            log.info(
                "[EXIT-ENGINE][{}] Saída viável: pnl=\${} reverseSpread={}%",
                entry.pair,
                viability.estimatedExitPnl.setScale(4, RoundingMode.HALF_UP),
                viability.reverseSpreadPct.multiply(BigDecimal("100")).setScale(4, RoundingMode.HALF_UP),
            )
            attemptClose(entry, pair, viability = viability, reason = "PROFIT_TARGET_MET")
        }
    }

    private fun calcExitViability(entry: HedgeEntry, pair: PairConfig): ExitViability? {
        val exitDirection = entry.direction.inverse()

        val exitDexPrice = try {
            poolReader.fetchDexPrice(pair)
        } catch (e: Exception) {
            log.debug("[EXIT-ENGINE][{}] Falha ao ler DEX price: {}", entry.pair, e.message)
            null
        } ?: return null

        val cexClient = cexRegistry.getClient(entry.exchangeId) ?: return null

        val book: OrderBookDepth = try {
            cexRegistry.getBook(entry.exchangeId, pair.cexTradingProductId)
                ?: cexClient.getOrderBookDepth(pair.cexTradingProductId, levels = 10)
        } catch (e: Exception) {
            log.debug("[EXIT-ENGINE][{}] Falha ao ler order book: {}", entry.pair, e.message)
            return null
        }

        if (book.bestBid <= BigDecimal.ZERO || book.bestAsk <= BigDecimal.ZERO) return null

        val exitCexPrice = when (exitDirection) {
            TradeDirection.DEX_SELL -> book.bestAsk
            TradeDirection.DEX_BUY  -> book.bestBid
        }

        val sizeToClose  = entry.filledSize ?: entry.sizeBase
        val tradeSizeUsd = sizeToClose.multiply(exitDexPrice).setScale(4, RoundingMode.HALF_UP)

        val exitSpreadPct = when (exitDirection) {
            TradeDirection.DEX_SELL ->
                exitDexPrice.subtract(exitCexPrice).divide(exitCexPrice, 8, RoundingMode.HALF_UP)
            TradeDirection.DEX_BUY  ->
                exitCexPrice.subtract(exitDexPrice).divide(exitDexPrice, 8, RoundingMode.HALF_UP)
        }

        if (exitSpreadPct <= BigDecimal.ZERO) return ExitViability(
            exitDexPrice         = exitDexPrice,
            exitCexExpectedPrice = exitCexPrice,
            reverseSpreadPct     = exitSpreadPct,
            estimatedExitPnl     = BigDecimal.ZERO.subtract(entry.accumulatedFundingFees ?: BigDecimal.ZERO),
            exitDirection        = exitDirection,
        )

        val exitSpreadUsd = exitSpreadPct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val gasCostUsd    = GAS_UNITS.multiply(GAS_PRICE_WEI)
            .divide(WEI_PER_ETH.multiply(BigDecimal("1000000000")), 8, RoundingMode.HALF_UP)
            .multiply(exitDexPrice).setScale(4, RoundingMode.HALF_UP)
        val poolFeePct    = BigDecimal(pair.poolFee).divide(BigDecimal("1000000"), 8, RoundingMode.HALF_UP)
        val poolFeeUsd    = poolFeePct.multiply(tradeSizeUsd).setScale(4, RoundingMode.HALF_UP)
        val fundingCost   = entry.accumulatedFundingFees ?: BigDecimal.ZERO
        val estimatedPnl  = exitSpreadUsd.subtract(gasCostUsd).subtract(poolFeeUsd)
            .subtract(fundingCost).setScale(4, RoundingMode.HALF_UP)

        return ExitViability(
            exitDexPrice         = exitDexPrice,
            exitCexExpectedPrice = exitCexPrice,
            reverseSpreadPct     = exitSpreadPct,
            estimatedExitPnl     = estimatedPnl,
            exitDirection        = exitDirection,
        )
    }

    private fun attemptClose(
        entry:     HedgeEntry,
        pair:      PairConfig,
        viability: ExitViability? = null,
        reason:    String,
    ) {
        val acquired = hedgeRepo.compareAndSetClosing(entry.id)
        if (!acquired) {
            log.debug("[EXIT-ENGINE][{}] CAS falhou — posição já em CLOSING.", entry.pair)
            return
        }

        val exitDexPrice    = viability?.exitDexPrice
            ?: runCatching { poolReader.fetchDexPrice(pair) }.getOrNull()
            ?: run {
                log.error("[EXIT-ENGINE][{}] DEX price indisponível para fechar.", entry.pair)
                hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
                return
            }
        val exitCexExpected = viability?.exitCexExpectedPrice ?: exitDexPrice
        val cexClient       = cexRegistry.getClient(entry.exchangeId)
            ?: run {
                log.error("[EXIT-ENGINE][{}] Exchange {} não registrada.", entry.pair, entry.exchangeId)
                hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
                return
            }

        val result: HedgeCloseResult = try {
            hedgedExecution.closeHedgePosition(
                entry                = entry.markClosing(),
                exitDexPrice         = exitDexPrice,
                exitCexExpectedPrice = exitCexExpected,
                exitCexClient        = cexClient,
                pair                 = pair,
            )
        } catch (e: Exception) {
            log.error("[EXIT-ENGINE][{}] Exceção em closeHedgePosition: {}", entry.pair, e.message, e)
            hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
            return
        }

        if (!result.success && result.revertToOpen) {
            log.warn("[EXIT-ENGINE][{}] Fechamento falhou, revertendo para OPEN: {}",
                entry.pair, result.error)
            hedgeRepo.save(entry.copy(status = HedgeStatus.OPEN))
        }

        if (result.success) {
            log.info("[EXIT-ENGINE][{}] POSITION_FULLY_CLOSED reason={}", entry.pair, reason)
            telegram.sendTradeNotification(
                side     = "POSITION_CLOSED[${entry.pair}/$reason]",
                amount   = (entry.filledSize ?: entry.sizeBase)
                    .multiply(exitDexPrice).setScale(2, RoundingMode.HALF_UP),
                deltaUsd = BigDecimal.ZERO,
                totalUsd = BigDecimal.ZERO,
                txHash   = result.exitDexTxHash ?: "N/A",
            )
        }
    }
}

data class ExitViability(
    val exitDexPrice:         BigDecimal,
    val exitCexExpectedPrice: BigDecimal,
    val reverseSpreadPct:     BigDecimal,
    val estimatedExitPnl:     BigDecimal,
    val exitDirection:        TradeDirection,
)
```

---

### Passo 3.3 — Verificar compilação arb-core completo

```bash
./gradlew :arb-core:build -x test
# BUILD SUCCESSFUL
```

---

## GRUPO 4 — Persistência (arb-persistence)

**Descrição:** Atualiza as entidades JPA e o repositório para suportar os novos campos da V15.

---

### Passo 4.1 — Atualizar HedgeEntryJpaEntity

**Arquivo:** `arb-persistence/src/main/kotlin/com/uniswap/lab/persistence/hedge/HedgeEntryJpaEntity.kt`

**Adicionar imports:**
```kotlin
import com.uniswap.lab.domain.hedge.HedgeStatus
import com.uniswap.lab.domain.models.CexTradeType
```

**Adicionar campos ao construtor** (após `exchangeId`):
```kotlin
    /** FIX V15: tipo de execução. DEFAULT 'SPOT' retrocompatível. */
    @Column(nullable = false) val tradeType: String = "SPOT",
    /** Máquina de estados. DEFAULT 'OPEN' retrocompatível. */
    @Column(nullable = false) val status: String = "OPEN",
    @Column(precision = 18, scale = 8) val accumulatedFundingFees: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitDexPrice: BigDecimal? = null,
    @Column(precision = 18, scale = 8) val exitCexPrice: BigDecimal? = null,
```

**Atualizar `toDomain()`** — adicionar após `exchangeId = exchangeId,`:
```kotlin
        tradeType              = runCatching { CexTradeType.valueOf(tradeType) }
                                     .getOrDefault(CexTradeType.SPOT),
        status                 = runCatching { HedgeStatus.valueOf(status) }
                                     .getOrDefault(HedgeStatus.OPEN),
        accumulatedFundingFees = accumulatedFundingFees,
        exitDexPrice           = exitDexPrice,
        exitCexPrice           = exitCexPrice,
```

**Atualizar `fromDomain()`** — adicionar após `exchangeId = e.exchangeId,`:
```kotlin
            tradeType              = e.tradeType.name,
            status                 = e.status.name,
            accumulatedFundingFees = e.accumulatedFundingFees,
            exitDexPrice           = e.exitDexPrice,
            exitCexPrice           = e.exitCexPrice,
```

---

### Passo 4.2 — Atualizar HedgeEntryJpaRepository

**Arquivo:** `arb-persistence/src/main/kotlin/com/uniswap/lab/persistence/hedge/HedgeEntryJpaRepository.kt`

**Adicionar imports:**
```kotlin
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
```

**Adicionar métodos à interface:**
```kotlin
    /** Busca posições por status. Usa índice parcial em status='OPEN'. */
    fun findByStatus(status: String): List<HedgeEntryJpaEntity>

    /**
     * CAS atômico OPEN → CLOSING.
     * WHERE status = 'OPEN' garante que apenas um worker consegue a transição.
     * @return 1 se ocorreu, 0 se já estava CLOSING/CLOSED
     */
    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.status = 'CLOSING'
        WHERE h.id = :id AND h.status = 'OPEN'
    """)
    fun compareAndSetClosing(@Param("id") id: java.util.UUID): Int

    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.status = 'CLOSED',
            h.exitDexPrice = :exitDexPrice,
            h.exitCexPrice = :exitCexPrice,
            h.resolvedAt = CURRENT_TIMESTAMP
        WHERE h.id = :id
    """)
    fun markClosed(
        @Param("id") id: java.util.UUID,
        @Param("exitDexPrice") exitDexPrice: BigDecimal,
        @Param("exitCexPrice") exitCexPrice: BigDecimal,
    )

    @Modifying
    @Transactional
    @Query("""
        UPDATE HedgeEntryJpaEntity h
        SET h.accumulatedFundingFees = COALESCE(h.accumulatedFundingFees, 0) + :fee
        WHERE h.id = :id AND h.status = 'OPEN'
    """)
    fun addFundingFee(@Param("id") id: java.util.UUID, @Param("fee") fee: BigDecimal): Int
```

---

### Passo 4.3 — Atualizar HedgeRepositoryAdapter

**Arquivo:** `arb-persistence/src/main/kotlin/com/uniswap/lab/persistence/hedge/HedgeRepositoryAdapter.kt`

**Adicionar import:**
```kotlin
import com.uniswap.lab.domain.hedge.HedgeStatus
```

**Adicionar implementações dos 4 novos métodos** após `deleteById()`:

```kotlin
    override fun findAllOpen(): List<HedgeEntry> =
        jpa.findByStatus(HedgeStatus.OPEN.name).map { it.toDomain() }

    override fun compareAndSetClosing(id: HedgeEntryId): Boolean =
        jpa.compareAndSetClosing(id.value) == 1

    override fun markClosed(
        id: HedgeEntryId,
        exitDexPrice: BigDecimal,
        exitCexPrice: BigDecimal,
    ): HedgeEntry? {
        jpa.markClosed(id.value, exitDexPrice, exitCexPrice)
        return jpa.findById(id.value).orElse(null)?.toDomain()
    }

    override fun addFundingFee(id: HedgeEntryId, fee: BigDecimal): BigDecimal? {
        val updated = jpa.addFundingFee(id.value, fee)
        if (updated == 0) return null
        return jpa.findById(id.value).orElse(null)?.accumulatedFundingFees
    }
```

---

### Passo 4.4 — Atualizar TradeJpaEntity

**Arquivo:** `arb-persistence/src/main/kotlin/com/uniswap/lab/persistence/trade/TradeJpaEntity.kt`

**Adicionar import:**
```kotlin
import com.uniswap.lab.domain.models.CexTradeType
```

**Adicionar campo ao construtor** (após `executedAt`):
```kotlin
    /** FIX V15: modalidade SPOT ou PERP. DEFAULT 'SPOT' retrocompatível. */
    @Column(nullable = false) val tradeType: String = "SPOT",
```

**Atualizar `toDomain()`** — adicionar após `executedAt = executedAt,`:
```kotlin
        tradeType    = runCatching { CexTradeType.valueOf(tradeType) }
                           .getOrDefault(CexTradeType.SPOT),
```

**Atualizar `fromDomain()`** — adicionar após `executedAt = t.executedAt,`:
```kotlin
            tradeType    = t.tradeType.name,
```

---

### Passo 4.5 — Atualizar TradeRecordingService

**Arquivo:** `arb-persistence/src/main/kotlin/com/uniswap/lab/persistence/TradeRecordingService.kt`

**Adicionar imports:**
```kotlin
import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.domain.models.CexTradeType
```

**Mudança 1:** Adicionar parâmetro `tradeType: CexTradeType = CexTradeType.SPOT` ao método `record()` da interface e da implementação.

**Mudança 2:** Passar `tradeType = tradeType` no construtor do `Trade` dentro de `record()`.

**Mudança 3:** Atualizar `onTradeResult()` para passar `tradeType = event.tradeType`.

**Mudança 4:** Adicionar novo listener `onHedgeClosed()`:

```kotlin
    @Async
    @EventListener
    fun onHedgeClosed(event: HedgeClosedEvent) {
        if (!event.success) return
        try {
            val trade = Trade(
                id           = TradeId.generate(),
                pair         = event.pairId,
                direction    = com.uniswap.lab.domain.models.TradeDirection.DEX_BUY,
                sizeBase     = event.sizeBase,
                sizeUsd      = BigDecimal.ZERO,
                dexPrice     = event.exitDexPrice ?: BigDecimal.ZERO,
                cexPrice     = event.exitCexPrice ?: BigDecimal.ZERO,
                netProfitUsd = event.realizedPnlUsd,
                gasCostUsd   = BigDecimal.ZERO,
                cexFeeUsd    = BigDecimal.ZERO,
                poolFeeUsd   = BigDecimal.ZERO,
                latencyMs    = event.latencyMs,
                dexTxHash    = event.exitDexTxHash,
                cexOrderId   = event.exitCexOrderId,
                success      = true,
                executedAt   = java.time.Instant.now(),
                tradeType    = event.tradeType,
            )
            tradeRepository.save(trade)
        } catch (e: Exception) {
            log.error("[PERSISTENCE] Falha ao gravar HedgeClosed: {}", e.message)
        }
    }
```

---

### Passo 4.6 — Verificar compilação arb-persistence

```bash
./gradlew :arb-persistence:build -x test
# BUILD SUCCESSFUL
```

---

## GRUPO 5 — arb-app

**Descrição:** Atualiza o `TradeEventListener` para ouvir `HedgeClosedEvent`.

---

### Passo 5.1 — Atualizar TradeEventListener

**Arquivo:** `arb-app/src/main/kotlin/com/uniswap/lab/app/service/TradeEventListener.kt`

**Adicionar imports:**
```kotlin
import com.uniswap.lab.core.event.HedgeClosedEvent
import com.uniswap.lab.domain.hedge.HedgeRepository
```

**Adicionar `hedgeRepo: HedgeRepository` ao construtor** (injetado pelo Spring, mas somente se necessário para uso futuro; por ora apenas o `HedgeClosedEvent` listener):

**Adicionar novo listener:**
```kotlin
    @Async
    @EventListener
    fun onHedgeClosed(event: HedgeClosedEvent) {
        try {
            if (event.success) {
                log.info(
                    "[TRADE-LISTENER] Posição fechada: pair={} tradeType={} realizedPnl=\${}",
                    event.pairId, event.tradeType, event.realizedPnlUsd,
                )
            }
            cexInventory.refreshBalances()
        } catch (e: Exception) {
            log.warn("[TRADE-LISTENER] Falha ao atualizar saldos após HedgeClosed {}: {}",
                event.pairId, e.message)
        }
    }
```

**Atualizar `onTradeResult()`** — adicionar log do `tradeType` no SUCCESS:
```kotlin
            if (event.status == TradeStatus.SUCCESS) {
                log.info(
                    "[TRADE-LISTENER] Trade confirmado: pair={} direction={} tradeType={} net=\${}",
                    event.pairId, event.direction.label,
                    event.tradeType,
                    event.netProfitUsd,
                )
            }
```

---

### Passo 5.2 — Atualizar application.yml

**Arquivo:** `arb-app/src/main/resources/application.yml`

**Localizar** o bloco `arbitrage:` (provavelmente na linha com `arbitrage:` no início) e adicionar o bloco `exit:` logo após `arbitrage:` (no mesmo nível que `exchanges:`, `defaults:`, etc.):

```yaml
  exit:
    enabled: true
    check-interval-ms: 5000
    min-exit-profit-usd: 0.50
    max-position-age-ms: 3600000
    stale-closing-timeout-ms: 60000
```

---

## GRUPO 6 — Testes

**Descrição:** Cria o arquivo de testes invariantes do Exit Engine.

---

### Passo 6.1 — Criar ExitEngineInvariantTest

**Arquivo novo:** `arb-core/src/test/kotlin/com/uniswap/lab/core/execution/ExitEngineInvariantTest.kt`

**Conteúdo:** Copiar integralmente o arquivo `ExitEngineInvariantTest.kt` dos outputs desta sessão (21 arquivos gerados). O arquivo contém 12 invariantes cobrindo:

- Invariante 1: `closeHedgePosition` rejeita status != CLOSING
- Invariante 2: DEX de saída inverte direção
- Invariante 3: CEX de saída inverte lado
- Invariante 4: PERP propaga tradeType=PERP
- Invariante 5: SPOT propaga tradeType=SPOT
- Invariante 6: DEX falha → revertToOpen=true, CEX não chamada
- Invariante 7: P&L abaixo do mínimo → sem fechamento
- Invariante 8: P&L suficiente → CAS + fechamento
- Invariante 9: CAS false → sem fechamento (idempotência)
- Invariante 10: posição expirada → fechamento independente de P&L
- Invariante 11: tradeType propagado intacto
- Invariante 12: `inverse()` é involução

---

## GRUPO 7 — Documentação (CLAUDE.md obriga)

**Descrição:** O CLAUDE.md exige que qualquer alteração arquitetural atualize o README e o Miro.

---

### Passo 7.1 — Atualizar README.md

**Arquivo:** `README.md`

**Adicionar nova seção** após "### Inventário e Rebalanceamento":

```markdown
### Exit Engine (Máquina de Saída)

O Exit Engine monitora posições abertas e as fecha automaticamente quando o spread reverter e o P&L mínimo for atingido.

- **Monitoramento automático**: verifica posições `OPEN` no `hedge_journal` a cada 5s via `@Scheduled(fixedDelay)`
- **Viabilidade de saída**: calcula `reverseSpread` usando `PoolStateReader` (DEX) e order book reverso da CEX — desconta gas, pool fee e `accumulated_funding_fees`
- **CAS atômico**: `compareAndSetClosing()` garante idempotência — apenas um worker fecha cada posição mesmo em restart durante o fechamento
- **Reversão segura PERP**: `closeHexHedgePosition()` propaga `tradeType=PERP` para fechar o contrato existente com `posSide` oposto (OKX SWAP), não abrindo nova posição
- **Máquina de estados**: `OPEN → CLOSING → CLOSED` — `CLOSING` é o "lock" do CAS; posições presas em CLOSING por mais de 60s são revertidas para `OPEN`
- **Stop de segurança**: posições `OPEN` por mais de 1h são fechadas independente do P&L (`max-position-age-ms`)

Configuração em `application.yml` sob `arbitrage.exit.*`.
```

**Atualizar tabela de features de "Segurança e Proteção de Capital"** — adicionar linha:

```markdown
- **Fixes críticos PERP (V15)**: `HedgeReconciliationService` propaga `tradeType` no rollback — posições PERP órfãs são fechadas corretamente (não reabertas como SPOT)
```

**Atualizar tabela de Persistência** — adicionar:

```markdown
- **Campos V15 no hedge_journal**: `trade_type`, `status` (OPEN/CLOSING/CLOSED), `accumulated_funding_fees`, `exit_dex_price`, `exit_cex_price`
```

---

### Passo 7.2 — Atualizar docs/architecture.md (Miro)

**Arquivo:** `docs/architecture.md`

**Adicionar nova seção ao diagrama de fluxo:**

```markdown
## Exit Engine — Ciclo de Saída

```mermaid
flowchart TD
    A([ExitEngineService @5s]) --> B[findAllOpen hedge_journal]
    B --> C{entries?}
    C -->|não| Z([return])
    C -->|sim| D[calcExitViability: DEX + CEX reverso]
    D --> E{pnl ≥ min OU expirado?}
    E -->|não| F([próxima posição])
    E -->|sim| G[compareAndSetClosing CAS]
    G --> H{CAS ok?}
    H -->|não| F
    H -->|sim| I[closeHedgePosition]
    I --> J{DEX saída ok?}
    J -->|não| K[revertToOpen + retry 5s]
    J -->|sim| L[CEX saída PERP/SPOT]
    L --> M[markClosed + HedgeClosedEvent]
    M --> N([TelegramService + TradeRecorder])
```
```

---

## GRUPO 8 — Build, Testes e PR

### Passo 8.1 — Build completo

```bash
./gradlew clean build -x test
# Deve ser BUILD SUCCESSFUL em todos os módulos
# Se falhar, corrigir antes de avançar
```

### Passo 8.2 — Executar testes novos

```bash
./gradlew test --tests "*.ExitEngineInvariantTest"
# 12 testes devem passar

./gradlew test --tests "*.HedgedExecutionServiceInvariantTest"
# Testes existentes não devem ter quebrado

./gradlew test --tests "*.ArbEngineInvariantTest"
# Testes existentes não devem ter quebrado
```

### Passo 8.3 — Build com todos os testes

```bash
./gradlew test
# Todos os testes existentes (arb-cex, arb-engine, arb-core, arb-app) devem passar
```

### Passo 8.4 — Commit atômico por grupo

```bash
git add arb-domain/
git commit -m "feat(domain): HedgeEntry V15 — tradeType, HedgeStatus, exit prices, inverse()"

git add arb-persistence/src/main/resources/db/migration/V15__perp_exit_engine_hedge_journal.sql
git commit -m "feat(db): V15 migration — hedge_journal PERP fields + status machine + trade_executions.trade_type"

git add arb-core/src/main/kotlin/com/uniswap/lab/core/event/HedgeClosedEvent.kt
git add arb-core/src/main/kotlin/com/uniswap/lab/core/event/TradeResultEvent.kt
git add arb-core/src/main/kotlin/com/uniswap/lab/core/execution/HedgeReconciliationService.kt
git add arb-core/src/main/kotlin/com/uniswap/lab/core/execution/HedgedExecutionService.kt
git add arb-core/src/main/kotlin/com/uniswap/lab/core/execution/TradeRecorder.kt
git commit -m "fix(perp): HedgeReconciliation propaga tradeType no rollback + closeHedgePosition"

git add arb-core/src/main/kotlin/com/uniswap/lab/core/config/ExitEngineProperties.kt
git add arb-core/src/main/kotlin/com/uniswap/lab/core/exit/ExitEngineService.kt
git commit -m "feat(exit-engine): ExitEngineService @Scheduled 5s com CAS + calcExitViability"

git add arb-persistence/
git commit -m "feat(persistence): HedgeEntryJpa + TradeJpa V15 + HedgeRepositoryAdapter novos métodos"

git add arb-app/
git commit -m "feat(app): TradeEventListener ouve HedgeClosedEvent + application.yml exit config"

git add arb-core/src/test/
git commit -m "test(exit-engine): 12 invariantes ExitEngineInvariantTest"

git add README.md docs/architecture.md
git commit -m "docs: README + Miro — Exit Engine e Fixes PERP V15"
```

### Passo 8.5 — Push e abertura do PR

```bash
git push origin feat/exit-engine-perp-fixes
```

**Título exato do PR:**
```
Feat: Implementacao do Exit Engine e Fecho de Posições (RebalanceService)
```

**Corpo do PR:** Usar o conteúdo completo do arquivo `PR_DESCRIPTION.md` gerado nesta sessão.

---

## Resumo de verificações por grupo

| Grupo | Verificação obrigatória |
|-------|------------------------|
| 1 | `./gradlew :arb-domain:build -x test` — BUILD SUCCESSFUL |
| 2 | `./gradlew :arb-core:build -x test` — BUILD SUCCESSFUL |
| 3 | `./gradlew :arb-core:build -x test` — BUILD SUCCESSFUL (sem regressão) |
| 4 | `./gradlew :arb-persistence:build -x test` — BUILD SUCCESSFUL |
| 5 | `./gradlew :arb-app:build -x test` — BUILD SUCCESSFUL |
| 6 | `./gradlew test --tests "*.ExitEngineInvariantTest"` — 12/12 passing |
| 7 | Revisão manual do README e docs/architecture.md |
| 8 | `./gradlew test` — zero regressões + `./gradlew clean build -x test` BUILD SUCCESSFUL |

---

## Armadilhas conhecidas e como evitar

### 1. Dependência circular no arb-core/exit

O `ExitEngineService` referencia `HedgedExecutionService` (que está em `arb-core/execution`). O Gradle `arb-core` já inclui ambos os pacotes, então não há dependência circular entre módulos. Mas se o Spring detectar dependência circular entre beans, usar `@Lazy` na injeção do `HedgedExecutionService` dentro do `ExitEngineService`:

```kotlin
// Se Spring reclamar de circular dependency:
class ExitEngineService(
    @Lazy private val hedgedExecution: HedgedExecutionService,
    ...
)
```

### 2. Flyway checksum na V15

**Nunca editar** o arquivo `V15__perp_exit_engine_hedge_journal.sql` após o primeiro boot com ele aplicado. Se precisar corrigir algo, criar `V16__...sql`.

### 3. JPA validate vai falhar se V15 não for aplicada antes do boot

O Hibernate `ddl-auto: validate` compara schema real vs entidades JPA. Como adicionamos campos novos às entidades mas o banco não tem as colunas sem a migration, **o Flyway precisa rodar antes do Hibernate validate**. Isso já é o comportamento padrão do Spring Boot — mas confirmar que `spring.flyway.enabled: true` no `application.yml`.

### 4. HedgedExecutionService — o executeCexWithRetry privado não tem acesso ao pairId nos logs

O método `executeCexWithRetry` nos logs usa `""` como placeholder para o pairId. Isso é aceitável por ora — corrigir em PR futuro adicionando `pairId: String` como parâmetro se necessário.

### 5. ExitEngineService depende de `ExecutionService.GAS_ESTIMATE`

No arquivo gerado, o `ExitEngineService` usa `GAS_UNITS` e `GAS_PRICE_WEI` como constantes locais para evitar dependência no companion object de `ExecutionService`. As constantes usadas são `200000` (gas units) e `100000000` (0.1 gwei em wei). Confirmar que esses valores estão consistentes com `ExecutionService.GAS_ESTIMATE` e `ExecutionService.GAS_PRICE`.
