# Arquitetura — Uniswap Arbitrage Bot

Documentação arquitetural para o board Miro: https://miro.com/app/board/uXjVJjgrBs4=/

---

## Fluxo Principal — ArbEngine.evaluate()

```mermaid
flowchart TD
    A([evaluate chamado]) --> B{cooldown global?}
    B -->|sim| Z([return])
    B -->|não| C[Coleta book CEX via WebSocket / REST fallback]
    C --> D{book válido?}
    D -->|não| Z
    D -->|sim| E[Obtém dexPrice via WebSocket / RPC fallback]
    E --> F{dexPrice ok?}
    F -->|não| Z
    F -->|sim| G[Calcula direção: DEX_BUY ou DEX_SELL]
    G --> H{cooldown direcional?}
    H -->|sim| Z
    H -->|não| I[SOR CEX: seleciona melhor bid/ask entre exchanges]
    I --> J[Calcula spread real bid/ask]
    J --> K{spread > 0?}
    K -->|não| Z
    K -->|sim| L[Verifica saldo ETH / USDC]
    L --> M[Calcula tradeSizeBase e tradeSizeUsd]
    M --> N{size > 0?}
    N -->|não| Z
    N -->|sim| O[Guard slippage: computeMaxTradeSizeForSlippage]
    O --> P[Calcula VWAP esperado]
    P --> Q{spreadWithVwap > 0?}
    Q -->|não| Z
    Q -->|sim| R[Calcula gasCostUsd, poolFeeUsd, cexFeeUsd]
    R --> S{tradeType == PERP?}
    S -->|não| T[fundingCostUsd = 0]
    S -->|sim| U[CexFundingRateService.getLatestFundingRate]
    U --> V{fundingRate adverso?}
    V -->|não / null| T
    V -->|sim| W{|rate| > maxFundingRatePct?}
    W -->|sim| X([SKIP TOXIC_FUNDING_RATE → return])
    W -->|não| Y[fundingCostUsd = |rate| × tradeSizeUsd]
    Y --> T2[dynamicFloor elevado]
    T --> AA[calculateDynamicMinSpread]
    T2 --> AA
    AA --> BB{spreadWithVwap > dynamicFloor?}
    BB -->|não| Z
    BB -->|sim| CC[checkCexBalance]
    CC --> DD{saldo ok?}
    DD -->|não| Z
    DD -->|sim| EE[checkPairTradeBalance]
    EE --> FF{balance ok?}
    FF -->|não| Z
    FF -->|sim| GG{DEX_BUY?}
    GG -->|sim| HH[reserveUsdc]
    GG -->|não| II[Guard: re-fetch dexPrice fresco]
    HH --> II
    II --> JJ{spread ainda válido?}
    JJ -->|não| Z
    JJ -->|sim| KK([executePairHedgedTrade])
```

---

## Serviços Periféricos (Event-Driven)

```mermaid
flowchart LR
    HES[HedgedExecutionService] -->|publica TradeResultEvent| EB[Spring EventBus]
    EB --> TR[TradeRecorder — persiste em PostgreSQL]
    EB --> TG[TelegramService — notificação]
    EB --> AM[ArbitrageMetrics — métricas Prometheus]
    FRS[CexFundingRateService] -->|polling @Scheduled 60s| OKX[OKX REST]
    FRS -->|polling @Scheduled 60s| BIN[Binance Futures REST]
    FRS -->|getLatestFundingRate O-1| AE[ArbEngine hot-path]
```

---

## Módulos Gradle

```mermaid
graph TD
    APP[arb-app\nSpring Boot entrypoint\nPairEngineConfig] --> ENG[arb-engine\nArbEngine\nAltArbEngine]
    APP --> CEX[arb-cex\nOkxTradeClient\nBinanceTradeClient\nCexFundingRateService]
    APP --> PER[arb-persistence\nFlyway migrations\nJPA entities]
    ENG --> CEX
    ENG --> CORE[arb-core\nHedgedExecutionService\nPairInventoryService\nSharedUsdcReserve]
    ENG --> DOM[arb-domain\nPairConfig\nCexExchangeConfig\nTradeDirection]
    CEX --> DOM
    CORE --> DOM
    MON[arb-monitor\nOkxPriceFeed\nUniswapDexPriceFeed] --> DOM
    ENG --> MON
```

---

## Schema Relevante — pair_cex_configs

| Coluna | Tipo | Default | Descrição |
|--------|------|---------|-----------|
| `exchange_id` | VARCHAR | — | Identificador da exchange (OKX, BINANCE) |
| `product_id` | VARCHAR | — | Símbolo do produto (ex: ETH-USDT-SWAP) |
| `trade_type` | VARCHAR | SPOT | SPOT ou PERP |
| `max_funding_rate_pct` | DECIMAL(10,6) | 0.001000 | **V14** — taxa adversa máxima tolerada por período de 8h |

---

## Decisão Funding Rate (PERP)

```
fundingRate = CexFundingRateService.getLatestFundingRate(exchangeId, productId)  [cache O(1)]

isFundingAdverse:
  DEX_SELL (LONG)  → fundingRate > 0
  DEX_BUY  (SHORT) → fundingRate < 0

fundingCostUsd = |rate| × tradeSizeUsd  (se adverso, senão 0)

if |rate| > maxFundingRatePct  →  SKIP[TOXIC_FUNDING_RATE]
else                           →  dynamicFloor += fundingCostUsd / tradeSizeUsd

null (desconhecido)            →  fail-open: custo = 0, trade prossegue
```

---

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
