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
    FFA[FundingFeeAccumulatorService] -->|@Scheduled 30min| OKXBILLS[OKX /account/bills type=8]
    FFA -->|acumula accumulated_funding_fees| HJ[hedge_journal PostgreSQL]
    HJ -->|desconta funding fees| EXIT[ExitEngineService — calcExitViability]
    HJ -->|leitura SQL nativa| MB[Metabase :3100\nDashboard cbBTC/USDC\nP&L · basis · funding · hold time]
```

---

## Módulos Gradle

```mermaid
graph TD
    APP[arb-app\nSpring Boot entrypoint\nPairEngineConfig] --> ENG[arb-engine\nArbEngine\nAltArbEngine]
    APP --> CEX[arb-cex\nOkxTradeClient\nBinanceTradeClient\nCexFundingRateService\nFundingFeeAccumulatorService]
    APP --> PER[arb-persistence\nFlyway migrations\nJPA entities]
    ENG --> CEX
    ENG --> CORE[arb-core\nHedgedExecutionService\nExecutionService\nDexAdapterRegistry\nUniswapV4DexAdapter\nUniswapV3DexAdapter\nGasPriceOracle\nNonceManager]
    ENG --> DOM[arb-domain\nPairConfig · DexProtocol\nDexSwapPort · DexSwapResult\nCexExchangeConfig · TradeDirection]
    CEX --> DOM
    CORE --> DOM
    MON[arb-monitor\nOkxPriceFeed\nUniswapDexPriceFeed] --> DOM
    ENG --> MON
```

---

## Arquitetura DEX Multi-Protocol

O bot suporta múltiplos protocolos DEX através do padrão **Port & Adapter** (Arquitetura Hexagonal).
Cada protocolo DEX é um bean Spring isolado que implementa `DexSwapPort`.
O `DexAdapterRegistry` roteia automaticamente cada par para o adapter correto sem modificar os engines.

```mermaid
flowchart TD
    AE[ArbEngine / AltArbEngine / PerpArbEngine]
    HES[HedgedExecutionService]
    BAE[BaseArbEngine.fetchDexPriceForPair\ncheckDexBalance · fetchPoolLiquidity]

    AE --> BAE
    BAE --> REG[DexAdapterRegistry\n.forPair pair]
    HES --> |executeDexLeg| REG

    REG --> |UNISWAP_V4| V4[UniswapV4DexAdapter\ndelega ExecutionService\n+ PoolStateReader]
    REG --> |UNISWAP_V3| V3[UniswapV3DexAdapter\nSwapRouter02.exactInputSingle\nslot0 direto no pool]
    REG --> |AERODROME 🔜| AER[AerodromeDexAdapter\nAerodromeRouter.swapExactTokensForTokens\ngetAmountOut para price]

    V4 --> ES[ExecutionService\nexecutePairTrade\npreloadedSqrtPrice ✓]
    V4 --> PSR[PoolStateReader\nfetchDexPrice]
    V3 --> RPC[Web3j RPC\nSwapRouter02 0x2626664c\nFactory 0x33128a8f]
    AER -.-> RPC2[Web3j RPC\nAerodromeRouter\nVelodrome V2 compatible]
```

### Invariantes da Arquitetura DEX

| Invariante | Implementação |
|---|---|
| **Zero Legging Risk** | CEX só é chamada após `DexSwapResult.success == true` — router não muda esse contrato |
| **Zero Fee Leakage** | `actualOutputAmount` é calculado via delta de saldo on-chain, não pelo `amount` teórico |
| **ETH nativo no V3** | `UniswapV3DexAdapter` retorna `DexSwapResult(success=false)` — falha segura, sem exceção no hot-path |
| **Fail-fast no boot** | `PairEngineConfig` rejeita boot se par usa `UNISWAP_V3` e `uniswap-v3.enabled=false` |
| **preloadedSqrtPrice** | Otimização V4 preservada — `executeDexLeg()` passa o parâmetro diretamente via `ExecutionService` |
| **Extensibilidade zero-friction** | Novo protocolo = novo bean `: DexSwapPort`; registry auto-descobre; zero mudança nos engines |

---

## Roadmap — Aerodrome Finance

O próximo adapter planejado é o **Aerodrome Finance** — AMM nativo da Base com o maior TVL da rede.

### Diferenças em relação ao V3 que exigem adapter próprio

| Aspecto | Uniswap V3 | Aerodrome V2 (Volatile) | Aerodrome CL (Concentrated) |
|---|---|---|---|
| Router | SwapRouter02 | AerodromeRouter | AerodromeRouter (CL) |
| Função de swap | `exactInputSingle(struct)` | `swapExactTokensForTokens(amounts, routes[])` | `exactInputSingle(struct)` similar V3 |
| ABI selector | `0x04e45aaf` | diferente | diferente |
| Precificação | `slot0()` direto no pool | `getAmountOut(amount, tokenIn, stable, factory)` no router | `slot0()` no pool CL |
| Pool discovery | `factory.getPool(tA, tB, fee)` | `factory.getPool(tA, tB, stable)` | `factory.getPool(tA, tB, tickSpacing)` |
| Fee tier | `uint24 fee` (100/500/3000/10000) | 0.02% (volatile) / 0.01% (stable) — fixo por pool | variável |

### Impacto no código

```kotlin
// Apenas isso é necessário para suportar Aerodrome:
@Bean
@ConditionalOnProperty("blockchain.aerodrome.enabled", havingValue = "true")
fun aerodromeDexAdapter(...): AerodromeDexAdapter = AerodromeDexAdapter(...)

// DexAdapterRegistry registra automaticamente
// BaseArbEngine, HedgedExecutionService — zero mudança
```

```sql
-- Ativar um par em Aerodrome
UPDATE pair_configs SET dex_protocol = 'AERODROME' WHERE id = 'USDC/USDbC';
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
    C -->|sim| D{filled == true?}
    D -->|não| F([ignorar — split fill guard])
    D -->|sim| E[calcExitViability: DEX + CEX reverso\ndesconta accumulated_funding_fees]
    E --> EE{pnl ≥ min OU expirado?}
    EE -->|não| F
    EE -->|sim| G[compareAndSetClosing CAS]
    G --> H{CAS ok?}
    H -->|não| F
    H -->|sim| I[closeHedgePosition]
    I --> J{DEX saída ok?}
    J -->|não| K[revertToOpen + retry 5s]
    J -->|sim| L[CEX saída PERP reduceOnly=true / SPOT]
    L --> M[markClosed + HedgeClosedEvent]
    M --> N([TelegramService + TradeRecorder])
```

---

## Infraestrutura On-Chain — Gas e Nonce (EIP-1559)

```mermaid
flowchart TD
    SHC[StartupHealthCheck] -->|inicializa após RPC check| NM[NonceManager\nReentrantLock + AtomicLong]
    ES[ExecutionService.sendSwap] --> GPO[GasPriceOracle\nbaseFee × 2 + priorityFee\nteto 10 gwei]
    ES --> NM
    NM -->|getAndIncrement| NONCE[nonce atômico]
    GPO -->|maxFeePerGas + maxPriorityFeePerGas| TX[RawTransaction EIP-1559]
    NONCE --> TX
    TX -->|eth_sendRawTransaction| BASE[Base L2 RPC]
    BASE -->|nonce inválido?| RESYNC[NonceManager.resync\neth_getTransactionCount]
    RESYNC --> NM
```

---

## OKX PERP — Sizing por Contrato (ctVal)

```
Entrada: tokenAmount (ex: 0.5 ETH)

1. contractValueCache.getOrFetch(instId)
   └─ GET /api/v5/public/instruments?instType=SWAP&instId=ETH-USDT-SWAP
   └─ extrai ctVal (ex: 0.01)

2. sz = floor(tokenAmount / ctVal)
   └─ floor(0.5 / 0.01) = 50 contratos

3. placeMarketOrder(instId, sz=50, reduceOnly=true para closes)

Sem ctVal: sz=0.5 → OKX interpreta como 0.5 contratos (≈ 0.005 ETH) ou rejeita
Com ctVal: sz=50  → OKX executa exatamente 0.50 ETH
```
