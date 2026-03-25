# Production Readiness Review — Bot Delta-Neutro HFT

**Data:** 2026-03-25
**Revisor:** Staff Engineer (HFT + EVM)
**Scope:** Análise completa de produção do bot de arbitragem delta-neutra Uniswap V4 (Base) ↔ CEX (OKX/Binance)

---

## Legenda de Severidade

| Ícone | Significado |
|-------|-------------|
| **P0** | Blocker de produção — risco de perda de capital |
| **P1** | Risco operacional grave — requer fix antes de produção |
| **P2** | Melhoria recomendada — reduz risco operacional |
| **OK** | Implementado corretamente |

---

## 1. GERAL

### 1.1 Arquitetura e Invariantes Delta-Neutra

| Item | Status |
|------|--------|
| Execução sequencial DEX → CEX | **OK** — CEX só executa após receipt on-chain |
| Zero Fee Leakage (actualOutputAmount) | **OK** — `dexResult.actualOutputAmount ?: amount` usado para sizing CEX |
| Zero Legging Risk | **OK** — Sem rollback de CEX; ORPHAN marking em caso de split fill |
| Eliminação do Mid-Price | **OK** — Spread calculado via Bid/Ask do order book, nunca mid-price |
| Hot-path livre de I/O | **OK** — DB writes e Telegram via `TradeResultEvent` assíncrono |
| Event-Driven (Spring Events) | **OK** — `@Async` listeners para periféricos |

### 1.2 Gestão de Risco

| Item | Status | Detalhe |
|------|--------|---------|
| Kill-switch (daily loss limit) | **P1** | Funciona, mas é **per-engine, não global**. Com 5 pares cada um com `dailyLossLimitUsd=500`, o drawdown máximo real é **$2.500**, não $500. Necessário um agregador global `SessionPnlAggregator` que some o P&L de todos os engines. |
| Kill-switch não fecha posições | **P1** | Quando o kill-switch dispara, bloqueia novas trades mas **não fecha as posições PERP abertas**. Estas continuam acumulando funding fees indefinidamente. O ExitEngine continua rodando, mas só fecha se o spread for favorável — em cenário de loss, pode nunca fechar. |
| Revert circuit breaker | **OK** | 5 reverts consecutivos → cooldown 5min por direção |
| Max concurrent PERP positions | **OK** | `AtomicInteger` com startup recovery do DB |
| PERP margin buffer 2x | **OK** | Exige margem = 2x nocional antes de abrir PERP |
| Funding rate guard | **OK** | Rejeita trades se `fundingRate > maxFundingRatePct` |
| PERP max unrealized loss | **OK** | ExitEngine fecha emergencialmente se `accumulatedFundingFees >= perpMaxUnrealizedLossUsd` |
| Position age limit (TTL) | **OK** | Fecha posições com `age > maxPositionAgeMs` (default 1h) |

### 1.3 Startup e Recovery

| Item | Status | Detalhe |
|------|--------|---------|
| Preflight checks (6 checks) | **OK** | RPC, wallet, CEX API, price feed, taker fee, trade size viability |
| Orphan reconciliation no startup | **OK** | `HedgeReconciliationService` verifica fills pendentes antes do loop |
| NonceManager init | **OK** | Sincroniza nonce via `eth_getTransactionCount(PENDING)` |
| Equity snapshot | **OK** | Grava estado do portfolio pré-operação |
| Crash mid-trade | **OK** | `HedgeEntry` persistido ANTES da execução DEX — recovery possível |

### 1.4 Concorrência e Thread Safety

| Item | Status | Detalhe |
|------|--------|---------|
| Engine isolation | **OK** | `scheduleWithFixedDelay` garante single-thread per pair |
| NonceManager | **OK** | `ReentrantLock` com timeout de 5s previne deadlock |
| `sessionNetPnl` | **OK** | `AtomicReference` com `updateAndGet()` |
| `openPerpPositions` | **OK** | `AtomicInteger` — O(1) guard sem I/O |
| HedgeEntry status CAS | **OK** | `compareAndSetClosing()` previne double-close |

### 1.5 Observabilidade

| Item | Status | Detalhe |
|------|--------|---------|
| Structured logging | **OK** | JSON events: `TRADE_DISPATCHING`, `TRADE_REVERT`, `HEDGE_SUCCESS` |
| Telegram alerts | **OK** | Trades, failures, orphans, heartbeat |
| Self-arbitrage detection | **OK** | Compara fill price vs market price post-trade |
| P&L divergence check | **OK** | 3-trade window compara P&L reportado vs equity delta |

### 1.6 Issues Gerais

**P1 — Leverage não é enforced no startup:**
O bot assume 1x cross leverage nos comentários e na validação de margem (2x buffer), mas **nunca chama `setLeverage(1x)` na API da OKX ou Binance no startup**. Se o operador configurou 5x manualmente na UI da exchange, o bot vai operar com 5x sem saber. Isso anula a proteção de margin buffer 2x e expõe a liquidação.

**Recomendação:** Adicionar um preflight check que:
1. Lê o leverage atual via API (`GET /api/v5/account/leverage-info` na OKX, `GET /fapi/v2/positionRisk` na Binance)
2. Se `leverage != 1`, chama `POST /api/v5/account/set-leverage` (OKX) / `POST /fapi/v1/leverage` (Binance)
3. Falha o boot se não conseguir setar 1x

**P2 — Sem health endpoint HTTP:**
Não há um `/health` ou `/readiness` endpoint para load balancers, Kubernetes probes ou monitoramento externo. Spring Actuator parece desabilitado.

**P2 — Sem métricas Prometheus/Micrometer:**
Para HFT é essencial ter métricas de latência (p50/p99), throughput, spread distribution, e fill rates exportadas para Grafana/Prometheus. O bot loga mas não exporta métricas estruturadas.

---

## 2. PERPÉTUOS (PERP)

### 2.1 OKX PERP

| Item | Status | Detalhe |
|------|--------|---------|
| Hedge mode (posSide) | **OK** | Mapeamento correto: open LONG=`buy/long`, close LONG=`sell/long`, open SHORT=`sell/short`, close SHORT=`buy/short` |
| reduceOnly enforcement | **OK** | Fechamento sempre com `reduceOnly=true` |
| Cross-margin (`tdMode=cross`) | **OK** | Corretamente configurado |
| Contract value (ctVal) | **OK** | Cached 24h, throws `IllegalStateException` se indisponível — não faz fallback silencioso |
| Funding rate monitoring | **OK** | Background `@Scheduled` a cada 60s, nunca no hot-path |
| Funding fee accumulation | **OK** | `FundingFeeAccumulatorService` a cada 30min via bills API |
| Invariant tests (posSide) | **OK** | 4 testes cobrindo abertura/fechamento de LONG e SHORT |

### 2.2 Binance PERP

| Item | Status | Detalhe |
|------|--------|---------|
| **Hedge mode (positionSide)** | **P0** | `BinanceTradeClient` **NÃO envia `positionSide`** nos parâmetros de futures. Se a conta Binance estiver em Hedge Mode (obrigatório para delta-neutra bi-direcional), **TODAS as ordens PERP falham** com erro `Invalid positionSide`. Se estiver em One-Way Mode, fechar uma posição pode acidentalmente abrir outra na direção oposta. |
| **reduceOnly não utilizado** | **P0** | O parâmetro `reduceOnly` é recebido na assinatura do método mas **nunca é adicionado ao body da request**. Para fechamento de posições, sem `reduceOnly=true`, uma ordem de close pode abrir uma posição nova na direção oposta se o size exceder a posição existente. |
| **Leverage/margin type não configurado** | **P0** | Não há chamada a `POST /fapi/v1/leverage` nem `POST /fapi/v1/marginType`. O bot não garante 1x cross. Se a conta tem 20x isolated (default Binance), risco de liquidação imediata. |
| Contract sizing | **P1** | Binance Futures usa `quantity` em base tokens, mas certos contratos (COIN-M) usam contracts. O bot assume linear (USDT-M) sem validação. |
| Fee estimation | **P1** | Binance **estima** fees via `takerCommission / 10000` do endpoint `/api/v3/account` (SPOT account!). Para Futures, o fee tier pode ser diferente. O P&L reportado pode divergir do real. |

### 2.3 Gestão de Posições PERP

| Item | Status | Detalhe |
|------|--------|---------|
| Position tracking (AtomicInteger) | **OK** | Incremento no fill, decremento no close, init do DB |
| Stale CLOSING recovery | **OK** | Posições em CLOSING > 60s revertidas para OPEN (max 2x antes de ORPHAN) |
| Emergency close (funding fees) | **OK** | `perpMaxUnrealizedLossUsd` trigger no ExitEngine |
| Exit viability check | **OK** | Calcula spread reverso + gas + pool fee + funding acumulado |

---

## 3. SPOT

### 3.1 Execução Spot

| Item | Status | Detalhe |
|------|--------|---------|
| OKX spot execution | **OK** | `tdMode=cash`, BUY com `tgtCcy=quote_ccy`, SELL com base size |
| Binance spot execution | **OK** | BUY com `quoteOrderQty`, SELL com `quantity` |
| Slippage protection (LIMIT IOC) | **OK** | Quando `priceLimit != null`, converte market → limit IOC (0.5% margem) |
| Balance validation | **OK** | SPOT DEX_BUY exige base token físico na CEX; DEX_SELL exige USDT |

### 3.2 Issues Spot

**P2 — Binance SPOT BUY com LIMIT IOC tem risco de underfill:**
Quando `priceLimit` é fornecido, o tamanho é calculado como `quoteSize / priceLimit`. Se o mercado mover entre o cálculo e a execução, a `quantity` pode ser insuficiente ou excessiva. Isso é mitigado pelo 0.5% de margem mas pode causar fills parciais.

**P2 — Sem validação de `minNotional` e `lotSize`:**
Binance rejeita ordens que não respeitam os filtros `MIN_NOTIONAL` (ex: min $5) e `LOT_SIZE` (ex: stepSize 0.001). O bot não consulta `GET /api/v3/exchangeInfo` para validar antes de enviar. Ordens de tamanho marginal podem ser rejeitadas repetidamente.

---

## 4. BINANCE

### 4.1 Integração Geral

| Item | Status | Detalhe |
|------|--------|---------|
| Autenticação HMAC-SHA256 | **OK** | `X-MBX-APIKEY` + `signature` query param |
| Timeouts (5s/10s/10s) | **OK** | Conectar/ler/escrever |
| Rate limit handling | **OK** | HTTP 429 com backoff, sem retry em order endpoints |
| `newClientOrderId` truncation | **OK** | `.take(36)` para respeitar limite Binance |

### 4.2 Issues Críticos Binance

**P0 — Binance PERP completamente incompleto para produção:**
O `BinanceTradeClient` é funcional para SPOT mas a implementação de PERP tem falhas graves:

1. **Sem `positionSide`**: Impossível operar em Hedge Mode
2. **Sem `reduceOnly`**: Risco de abrir posição oposta ao fechar
3. **Sem `setLeverage`**: Herda leverage da conta (pode ser 20x)
4. **Sem `marginType`**: Herda margin type da conta (pode ser ISOLATED)
5. **Fee do SPOT aplicada ao PERP**: `takerCommission` vem de `/api/v3/account` (SPOT), não de `/fapi/v1/account` (Futures)

**Impacto:** Se algum par estiver configurado com `cexExchange=BINANCE` + `tradeType=PERP`, o bot vai:
- Falhar em Hedge Mode (erro de API)
- Ou em One-Way Mode: operar sem `reduceOnly`, com leverage e margin type desconhecidos

**Recomendação:** Bloquear `BINANCE + PERP` com um guard explícito no `PairEngineConfig` até a implementação ser completada, ou implementar:
```kotlin
// Startup preflight para Binance Futures
POST /fapi/v1/positionSide/dual → {"dualSidePosition": true}
POST /fapi/v1/leverage → {"symbol": "...", "leverage": 1}
POST /fapi/v1/marginType → {"symbol": "...", "marginType": "CROSSED"}

// Na ordem PERP
params["positionSide"] = if (reduceOnly) {
    if (sideUpper == "SELL") "LONG" else "SHORT"
} else {
    if (sideUpper == "BUY") "LONG" else "SHORT"
}
if (reduceOnly) params["reduceOnly"] = "true"
```

**P1 — Order book depth Binance limitado:**
`getOrderBookDepth` usa `/api/v3/depth` (SPOT). Para Futures, deveria usar `/fapi/v1/depth`. Isso significa que o SOR (Smart Order Routing) está comparando o book SPOT da Binance com books potencialmente de PERP — apples to oranges.

**P2 — `getBestBidAsk` retorna (0,0) silenciosamente:**
Em caso de erro, retorna `Pair(BigDecimal.ZERO, BigDecimal.ZERO)` sem exceção. O `BestBookCexRouter` pode selecionar Binance como "melhor" book com preços zero. Deveria retornar null para exclusão automática.

---

## 5. OKX

### 5.1 Integração Geral

| Item | Status | Detalhe |
|------|--------|---------|
| Autenticação HMAC-SHA256 | **OK** | Headers `OK-ACCESS-*` com timestamp ISO-8601 (3 casas decimais) |
| Timeouts (5s/10s/10s) | **OK** | |
| Rate limit handling | **OK** | Códigos 50011/50013 + HTTP 429 com backoff |
| Sem retry em order endpoints | **OK** | Previne ordens duplicadas |
| Public client separado | **OK** | `PUBLIC_HTTP_CLIENT` estático para endpoints sem auth |

### 5.2 PERP OKX

| Item | Status | Detalhe |
|------|--------|---------|
| Hedge mode posSide mapping | **OK** | Correto e testado com 4 invariantes |
| ctVal conversion | **OK** | Cache 24h, fail-hard se indisponível |
| Funding rate query (public) | **OK** | Sem auth, background only |
| Funding bills accumulation | **OK** | `type=8` bills, soma absoluta do `pnl` |

### 5.3 Issues OKX

**P1 — Timestamp precision dependency:**
O `OK-ACCESS-TIMESTAMP` é formatado com exatamente 3 casas decimais de milissegundos. Se o formato do `Instant.now()` mudar entre versões de JVM (ex: microsegundos em JDK 17+ vs millisegundos em JDK 11), a assinatura será rejeitada silenciosamente com `Invalid Sign`.

**Recomendação:** Forçar formato explícito:
```kotlin
val ts = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
    .withZone(ZoneOffset.UTC)
    .format(Instant.now())
```

**P2 — `getBestBidAsk` retorna (0,0) em erro:**
Mesmo problema da Binance. Pode causar seleção errônea no SOR.

**P2 — Cache de ctVal sem invalidação forçada:**
O cache de `ctVal` tem TTL de 24h, mas se a OKX alterar o contract value mid-session (raro mas possível em eventos de reestruturação), o bot enviará sizes errados por até 24h.

---

## Resumo Executivo

### Pronto para Produção?

| Componente | Veredicto |
|-----------|-----------|
| **OKX SPOT** | **SIM** — Pronto para produção |
| **OKX PERP** | **SIM, com ressalva** — Adicionar `setLeverage(1x)` no startup |
| **Binance SPOT** | **SIM, com ressalvas** — Adicionar validação de `minNotional`/`lotSize` |
| **Binance PERP** | **NÃO** — P0 blocker: falta `positionSide`, `reduceOnly`, leverage setup |
| **Infra/Geral** | **SIM, com ressalvas** — Agregar P&L global, enforce leverage, health endpoint |

### Ações Prioritárias (Ordem de Execução)

1. **[P0] Bloquear Binance PERP** — Guard no `PairEngineConfig` que rejeita `BINANCE + PERP` até implementação completa
2. **[P0] Implementar Binance PERP corretamente** — `positionSide`, `reduceOnly`, leverage, margin type
3. **[P1] Enforce leverage 1x no startup** — Preflight check para OKX e Binance
4. **[P1] Agregar daily loss limit globalmente** — `SessionPnlAggregator` que soma todos os engines
5. **[P1] Kill-switch deve forçar close de PERPs** — Quando ativado, fechar todas as posições PERP abertas imediatamente (market order)
6. **[P1] Binance order book depth para Futures** — Usar `/fapi/v1/depth` quando `tradeType=PERP`
7. **[P1] Binance fee rate para Futures** — Usar `/fapi/v1/account` ao invés de `/api/v3/account`
8. **[P2] Health/readiness endpoint** — Spring Actuator ou endpoint custom
9. **[P2] Métricas Prometheus** — Latências, fill rates, spread distribution
10. **[P2] Validação minNotional/lotSize Binance** — Consultar `exchangeInfo` no startup

---

*Review baseada na análise estática completa do codebase. Recomenda-se validação em testnet antes de ir para mainnet com capital real.*
