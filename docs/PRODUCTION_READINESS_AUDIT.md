# Auditoria de Produção — Bot Delta-Neutro HFT (Uniswap V4 × CEX)

**Data:** 2026-03-24
**Auditor:** Análise automatizada (HFT + EVM specialist review)
**Scope:** Arbitragem delta-neutra Uniswap V4 (Base L2) ↔ CEXs (OKX/Binance), SPOT + PERP

---

## 1. GERAL (Arquitetura, Infra, Risk Management)

### Problemas Críticos (P0 — Bloqueiam produção)

| # | Problema | Ficheiros | Impacto |
|---|----------|-----------|---------|
| G1 | **ORPHAN sem recovery automático** — Quando CEX falha após DEX sucesso, `HedgeEntry` vira ORPHAN mas `ExitEngineService` ignora ORPHANs explicitamente. Posição on-chain fica unhedged indefinidamente. | `HedgedExecutionService.kt:293-299`, `ExitEngineService.kt:159-165` | Risco direcional ilimitado |
| G2 | **Nonce race condition no startup** — `NonceManager` usa lazy init. Se 2+ engines chamam `getAndIncrement()` antes de `initialize()`, ambos fazem fetch on-chain simultâneo → nonce duplicado → tx revertida. | `NonceManager.kt:43-65, 60-72` | Transações on-chain falham |
| G3 | **Gas price hardcoded vs GasPriceOracle** — Config diz `gas-price-gwei: 0.1` "apenas para estimar", mas evidências sugerem que `ExecutionService` usa constante fixa. `GasPriceOracle` existe mas pode não estar wired. Na Base L2 com baseFee volátil, 0.1 gwei é insuficiente. | `application.yml:44-45`, `GasPriceOracle.kt` | Txs não incluídas na mempool |
| G4 | **`Thread.sleep()` no hot-path** — `OkxTradeClient` e `HedgedExecutionService` usam blocking sleeps em retry loops. Com 10+ engines simultâneos, contention de thread bloqueia todas as trades. | `OkxTradeClient.kt:424,457,466`, `HedgedExecutionService.kt:655` | Latência degrada para segundos |
| G5 | **Sem graceful shutdown** — Não existe drain mechanism para fechar posições no kill signal. Deixa estado on-chain pendente. | — | Posições órfãs no restart |

### Problemas Altos (P1)

| # | Problema | Impacto |
|---|----------|---------|
| G6 | **`ReentrantLock` sem timeout** no `NonceManager` — `lock.lock()` sem `tryLock(timeout)`. Thread crashada trava toda arbitragem. | Deadlock total |
| G7 | **Sem circuit breaker global** — Se OKX API cai, cada engine retenta independentemente. Sem coordenação, log spam massivo, sem alerta ao operador. | Degradação silenciosa |
| G8 | **DB persist antes do DEX** — `HedgeEntry` persistida antes da execução DEX. Crash entre DB write e DEX = entry órfã. Sem 2PC ou saga. | Reconciliação manual |
| G9 | **`CexInventoryService.snapshot()=null` quando balance=0** — Zero é balance válido, mas retorna null (interpretado como "dados indisponíveis"). Guards `?: return false` rejeitam trades legítimas. | Trades bloqueadas incorretamente |
| G10 | **Sem VaR / exposure limits agregados** — Não há tracking de exposição total across SPOT + PERP + ambas exchanges. | Risco não monitorado |

### Funcionalidades Ausentes

- **MEV Protection**: Nenhuma integração com Flashbots/MEV-Blocker. Market orders on-chain expostas ao sandwich attack.
- **Simulação pre-execution**: Sem `eth_call` dry-run antes de submeter tx real.
- **Adaptive retry**: Delays fixos, não adaptam à latência observada.
- **Order flow simulator / backtester**: Apenas teste ao vivo.
- **Daily P&L dashboard**: Métricas via Micrometer existem mas sem dashboard consolidado.

---

## 2. PERPÉTUOS (Funding, Margin, Liquidação)

### Problemas Críticos (P0)

| # | Problema | Ficheiros | Impacto |
|---|----------|-----------|---------|
| P1 | **`FundingRateService` é opcional/nullable** — Se não injetado, funding cost = ZERO na avaliação P&L. Trades PERP entram sem considerar funding, podendo ser unprofitable. | `ArbEngine.kt:71-75, 397` | Entry em trades com funding adverso |
| P2 | **Sem proteção contra liquidação** — Leverage 1x cross, mas não há monitor de margin ratio. Se preço move 50%+ (altcoin), liquidação parcial possível. | — | Perda de margin |

### Problemas Altos (P1)

| # | Problema | Impacto |
|---|----------|---------|
| P3 | **`FundingFeeAccumulator` roda a cada 30min** — Funding é cobrado a cada 8h, mas rate muda continuamente. 30min granularity é suficiente para acumulação, mas perde visibility real-time. | P&L stale por 30min |
| P4 | **ctVal cache TTL = 24h** — Se OKX mudar contract value (raro mas possível em hard fork), bot calcula sizing errado por até 24h. | Sizing 10-100x errado |
| P5 | **`posSide` mapping sem validação** — Opening LONG=buy/long, Closing LONG=sell/long/reduceOnly. Se `HedgeEntry` tem side errado no DB, CEX order abre posição nova em vez de fechar. | Dobra exposição |
| P6 | **Gas units hardcoded = 200k para exit** — Exit PERP vs SPOT têm gas costs diferentes. Single constant subestima/superestima gas cost no P&L calc. | Exit P&L ±30-50% erro |

### O que está BEM

- `reduceOnly=true` no close PERP — previne abertura acidental de posição oposta
- Cross margin 1x — capital efficient, sem alavancagem excessiva
- Funding fee accumulation via bills API type=8 — auditável
- ctVal fetch com `IllegalStateException` se indisponível — fail-fast correto

---

## 3. SPOT (Execução, Balances, Slippage)

### Problemas Críticos (P0)

| # | Problema | Ficheiros | Impacto |
|---|----------|-----------|---------|
| S1 | **Sem slippage protection nas CEX market orders** — Ambos OKX e Binance enviam market order sem price limit. Se book afinar entre quote e exec, fill a preço terrível. | `OkxTradeClient.kt:82-138`, `BinanceTradeClient.kt:85-100` | Trade "lucrativa" vira loss |
| S2 | **Order polling timeout = 1s (5×200ms)** — Se CEX está lenta, order aparece como "not filled" após 1s. Bot pode interpretar como falha quando order ainda está pendente. | `OkxTradeClient.kt:153` | False negative → ORPHAN |

### Problemas Altos (P1)

| # | Problema | Impacto |
|---|----------|---------|
| S3 | **Binance fee = ZERO no `CexOrderResult`** — Binance bakes fees into fill qty mas client retorna fee=0. P&L overestimated. | P&L inflado |
| S4 | **SPOT DEX_BUY requer physical altcoin balance** — Para hedge SPOT em DEX_BUY, `CexInventoryService` exige balance do token. Se balance=0, `snapshot()=null` → trade incorretamente bloqueada. | Trades perdidas |
| S5 | **`bufferMultiplier = 1.005` (0.5%)** — Buffer fixo para slippage em balance check. Em alta volatilidade, 0.5% pode ser insuficiente. | Insufficient funds error |

### O que está BEM

- Zero Fee Leakage: `dexResult.actualOutputAmount ?: amount` — usa output real da DEX
- Sequential execution: CEX só executa SE DEX retornar recibo on-chain
- BUY SPOT usa `tgtCcy=quote_ccy` (OKX) e `quoteOrderQty` (Binance) — sizing correto em quote
- SELL SPOT usa base quantity — espelha DEX output

---

## 4. BINANCE (Integração Específica)

### Problemas Críticos (P0)

| # | Problema | Ficheiros | Impacto |
|---|----------|-----------|---------|
| B1 | **Sem retry para rate limit (HTTP 429)** — `BinanceTradeClient.execute()` não tem retry. OKX tem 3 retries com backoff. Binance falha na primeira rate limit. | `BinanceTradeClient.kt:325-332` | Trades perdidas |
| B2 | **Fee = ZERO em todos os resultados** — Binance não retorna fee separadamente. Client hardcoda fee=0. P&L de toda trade Binance está overestimated. | `BinanceTradeClient.kt` | P&L incorreto |

### Problemas Altos (P1)

| # | Problema | Impacto |
|---|----------|---------|
| B3 | **One-Way Mode assumed** — Binance PERP assume One-Way Mode (sem `positionSide`). Se conta está em Hedge Mode, orders falham silenciosamente. | Orders rejeitadas |
| B4 | **Order book = top 20 levels only** — `@depth20@100ms`. Para sizing grande, VWAP com 20 levels pode ser insuficiente. OKX usa full book (400 levels). | VWAP impreciso |
| B5 | **`clientOrderId` capped a 36 chars** — Se UUID gera >36 chars, Binance rejeita. Truncation implementada mas sem log de warning. | Silent truncation |
| B6 | **Sem funding rate header inspection** — Binance retorna `X-MBX-USED-WEIGHT` nos headers. Não inspecionado. Bot não sabe quão perto está do rate limit. | Rate limit surprise |

### O que está BEM

- Auth HMAC-SHA256 correta com timestamp
- `avgPrice` calculado como `cummulativeQuoteQty / executedQty` — correto
- Funding rate via `/fapi/v1/fundingRate` implementado
- WebSocket reconnect com exponential backoff (5s→60s)

---

## 5. OKX (Integração Específica)

### Problemas Críticos (P0)

| # | Problema | Ficheiros | Impacto |
|---|----------|-----------|---------|
| O1 | **Rate limit body-parsing pode mascarar duplicatas** — Detecção via `body.contains("50011")` acontece APÓS `response.isSuccessful=true`. Se rate limit ocorre após order submission mas antes do response parse, retry cria order duplicada com novo `clientOrderId`. | `OkxTradeClient.kt:444-472` | Ordem duplicada |
| O2 | **Blocking sleep no `execute()`** — 500ms, 1000ms, 2000ms de sleep síncrono no hot-path durante retries. | `OkxTradeClient.kt:453-472` | Bloqueia engine thread |

### Problemas Altos (P1)

| # | Problema | Impacto |
|---|----------|---------|
| O3 | **`cancelOrder` requer `instId`** — Overloaded `cancelOrderWithInst` existe mas inconsistência na interface. | Dificuldade de cancel |
| O4 | **Timestamp truncation manual para ms** — ISO-8601 com exatamente 3 decimais para evitar code 50112. Frágil se timezone/locale mudar. | Auth failure |
| O5 | **Sem jitter no backoff de reconnect WebSocket** — Backoff 5s→60s sem randomização. Múltiplas instâncias reconectam simultaneamente. | Thundering herd |
| O6 | **Fee field ocasionalmente null** — Tratado como ZERO (graceful), mas pode subestimar custos em trades de alto volume. | P&L ligeiramente inflado |

### O que está BEM

- ctVal fetch com fail-fast (`IllegalStateException`) — previne sizing 100x errado
- PERP `posSide` mapping correto (long/short + reduceOnly)
- `avgPx` preferido sobre `fillPx` — VWAP real
- Full order book depth (400 levels) via WebSocket
- Stale guard 5s no book — previne decisões com dados velhos
- Ping keepalive a cada 25s

---

## Resumo Executivo

| Categoria | Críticos (P0) | Altos (P1) | Veredicto |
|-----------|---------------|------------|-----------|
| **Geral** | 5 | 5 | **Não pronto** |
| **Perpétuos** | 2 | 4 | **Risco alto** |
| **Spot** | 2 | 3 | **Risco médio** |
| **Binance** | 2 | 4 | **Não pronto** |
| **OKX** | 2 | 4 | **Risco médio** |
| **TOTAL** | **13** | **20** | **NÃO PRONTO** |

### Top 5 Bloqueadores (por ordem de risco financeiro)

1. **ORPHAN recovery** (G1) — risco direcional ilimitado em posição on-chain sem hedge
2. **Slippage protection CEX** (S1) — market orders sem price limit invertem P&L
3. **Rate limit duplicate orders OKX** (O1) — dobra exposure involuntariamente
4. **Nonce race condition** (G2) — txs on-chain revertidas, gas desperdiçado
5. **Gas price hardcoded** (G3) — txs não incluídas na Base L2

### Plano de Implementação Proposto

**Sprint 1 — P0 (5 dias):**
- [ ] Implementar ORPHAN recovery service com background reconciliation
- [ ] Forçar `NonceManager.initialize()` em `@PostConstruct`
- [ ] Verificar wiring do `GasPriceOracle` no `ExecutionService`
- [ ] Adicionar slippage tolerance em market orders CEX (price limit)
- [ ] Adicionar retry com backoff no `BinanceTradeClient`
- [ ] Resolver rate limit detection OKX (check headers antes, não body depois)
- [ ] Tornar `FundingRateService` obrigatório para trades PERP

**Sprint 2 — P1 (5 dias):**
- [ ] `tryLock(timeout)` no `NonceManager`
- [ ] Circuit breaker global para CEX health
- [ ] Fix Binance fee extraction
- [ ] Fix `CexInventoryService` snapshot null vs zero
- [ ] Gas model por `tradeType` no `ExitEngine`
- [ ] Graceful shutdown com position drain
- [ ] Jitter nos backoffs de WebSocket reconnect
