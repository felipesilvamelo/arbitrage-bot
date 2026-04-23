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
    FF -->|sim| PMH{PerpMarginHealthCheck\ncanOpenNewPosition?}
    PMH -->|não\nmarginRatio < 0.30| Z
    PMH -->|sim / SPOT| GG{DEX_BUY?}
    GG -->|sim| HH[reserveUsdc]
    GG -->|não| II[Guard: re-fetch dexPrice fresco]
    HH --> II
    II --> JJ{spread ainda válido?}
    JJ -->|não| Z
    JJ -->|sim| KK([executePairHedgedTrade])
```

---

## Alavancagem PERP e Observabilidade de Margem (Onda 2 — Leverage 2x)

Ao operar posições PERP com leverage > 1x, o bot monitora a saúde da conta CEX
em background via `CexAccountHealthService` e propaga o snapshot por evento Spring
para serviços desacoplados (health check, kill-switch, métricas, alertas).

```mermaid
flowchart TD
    SCH([@Scheduled 30s]) --> CAHS[CexAccountHealthService\nsnapshot por exchange\nequity / maintenanceMargin / marginRatio]
    CAHS --> OKX_API[OKX /api/v5/account/balance]
    CAHS --> BIN_API[Binance /fapi/v2/account]
    CAHS -->|publishEvent CexAccountHealthUpdated| EB[Spring EventBus]

    EB --> PMH[PerpMarginHealthCheck\ncanOpenNewPosition marginRatio ≥ 0.30\nisExitAllowed SEMPRE true]
    EB --> MCL[MarginCriticalKillSwitchListener\ntrip quando marginRatio < 0.15]
    EB --> MAL[MarginAlertListener\nWARNING 0.30 · CRITICAL 0.15\ndedup 5 min por exchange]
    EB --> CAHM[CexAccountHealthMetrics\narb.cex.equity.usd\narb.cex.margin_ratio\narb.cex.free_margin_pct\narb.cex.unrealized_pnl.usd]

    PMH -->|blockReason| PAE[PerpArbEngine.evaluateRiskGuards\nSKIP MARGIN_HEALTH]
    MCL --> GKS[GlobalKillSwitch.trip\nclose-all PERPs]
    MAL --> TG[TelegramNotifier.sendOperationalAlert]
    CAHM --> PROM[Prometheus / Grafana]

    subgraph "Startup (CexLeverageEnforcerCheck)"
        SL[CexLeverageEnforcerCheck] --> LEV[OkxTradeClient.setLeverage\nBinanceTradeClient.setLeverage + setMarginType CROSSED]
        LEV --> CFG[(pair_cex_configs.leverage\nV33 migration)]
    end
```

### Invariante `inv.20` — Exits irrestritos sob margem crítica

```
PerpMarginHealthCheck:
  marginRatio ≥ 0.30  → canOpenNewPosition() = true
  marginRatio < 0.30  → canOpenNewPosition() = false   (SKIP[MARGIN_HEALTH])
  qualquer marginRatio → isExitAllowed()     = true    (sempre permite unwind)
  marginRatio == null  → canOpenNewPosition() = true   (fail-open no boot)
```

Racional: interromper exit sob margem crítica piora o delta-break (perna DEX já
foi fechada mas CEX continua aberta), transformando uma margem baixa em perda
realizada. O único gate válido sob margem crítica é o kill-switch, que fecha
TUDO simultaneamente via `GlobalKillSwitch.trip()`.

### Matemática de margem com leverage

```
PerpMarginService.hasAdequatePerpMargin:
  effectiveLeverage = leverage.coerceAtLeast(1)
  required = (tradeSize × cexAsk × bufferMultiplier) / effectiveLeverage + minCexQuoteReserve
  return quoteBalance ≥ required

CexInventoryService.hasAdequateBalance (branch PERP):
  mesmo divisor por leverage → libera ~50% do USDT em 2x

CexInventoryService.hasAdequateBalance (branch SPOT):
  leverage IGNORADO → exige saldo físico do quote/base token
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
    MON[arb-monitor\nOkxPriceFeed\nUniswapDexPriceFeed V4-only\nWalletStateFeed wallet-scoped] --> DOM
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

Cache miss (null):
  if isRegisteredPerp(exchangeId, productId) && !hasRateForProduct(exchangeId, productId)
    →  SKIP[FUNDING_CACHE_COLD]          (fail-closed per-product, ver ADR)
  else
    →  fundingCostUsd = 0, trade prossegue (fail-open — produto não-PERP)

isFundingAdverse:
  DEX_SELL (LONG)  → fundingRate > 0
  DEX_BUY  (SHORT) → fundingRate < 0

fundingCostUsd = |rate| × tradeSizeUsd  (se adverso, senão 0)

if |rate| > maxFundingRatePct  →  SKIP[TOXIC_FUNDING_RATE]   (por par + exchange)
else                           →  dynamicFloor += fundingCostUsd / tradeSizeUsd

Guard dinâmico de saída (ExitEngineService @5s):
  guardPct = pair.perpFundingGuardPct ?: props.perpFundingGuardPct   (override por par)
  if accumulatedFundingFees ≥ notionalUsd × guardPct
    →  attemptClose(reason = "PERP_FUNDING_GUARD_EXCEEDED")
```

---

## ADR — Hardening de Funding Threshold e Position Sizing

**Status:** Aceito. **Data:** 2026-04-20. **Escopo:** `arb-engine`, `arb-cex`, `arb-core`, `arb-domain`.

### Contexto

Diagnóstico dos dois eixos críticos de capital do bot delta-neutro identificou 5 gaps:

1. `perp-margin-buffer-multiplier` no YAML estava em **1.1×**, contrariando o próprio
   comentário inline (mínimo recomendado 1.2×) e o default da classe Kotlin (1.5×).
2. `maxSlippageBps = 10` estava **hardcoded** em `BaseArbEngine`, rejeitando pares com
   spread nativo maior como `NO_LIQUIDITY` — problema em altcoins.
3. O guard dinâmico `perp-funding-guard-pct` era **global**, impossibilitando calibrar
   pares de alta liquidez (ETH/BTC) separadamente de altcoins com funding historicamente
   volátil.
4. `CexFundingRateService` operava **fail-open** no cache vazio: os primeiros ~60s pós-boot
   (ou produtos PERP recém-registrados) abriam posições **sem validar o funding** —
   viola a invariante de nunca abrir posição cega.
5. O **self-arbitrage check** só rodava no endpoint REST `PairSizingController` — nunca no
   hot-path de execução.

### Decisão

Introduzir **três overrides por par** em `PairConfig` e um **guard fail-closed per-product** no cache de funding:

| Campo / Método | Camada | Comportamento |
|---|---|---|
| `PairConfig.maxBookSlippageBps` | domain | Substitui o valor hardcoded em `BaseArbEngine.computeMaxTradeSizeForSlippage`. Default 10 bps preserva comportamento. |
| `PairConfig.selfArbBookDepthRatio` | domain | Novo guard no hot-path: `tradeSizeBase > maxSafeSize × ratio` → `SKIP[SELF_ARB_RISK]`. Default 0.9. |
| `PairConfig.perpFundingGuardPct` | domain | Override nullable; `ExitEngineService` usa `pair.x ?: props.x`. Fallback preserva semântica global. |
| `CexFundingRateService.hasRateForProduct()` + `isRegisteredPerp()` | cex | `PerpArbEngine` faz fail-closed com `SKIP[FUNDING_CACHE_COLD]` quando produto é PERP registrado E cache não possui rate **deste produto específico**. Granularidade per-product evita que o warm-up de um produto libere outro cujo rate nunca foi obtido. |

Também corrigido o default do YAML: `perp-margin-buffer-multiplier: 1.1` → `1.2`.

### Alternativas consideradas

- **Unificar `perpFundingGuardPct` apenas no DB (`pair_cex_configs`)**, como já é feito para
  `maxFundingRatePct`. Rejeitado: o guard é por *par* (impacta a posição inteira, spot+perp),
  não por combinação par+exchange. Manter em `PairConfig` é coerente.
- **Sempre fail-closed** (bloquear se qualquer cache miss). Rejeitado: produtos SPOT ou
  exchanges sem suporte a funding cairiam em skip permanente. A combinação
  `isRegisteredPerp() && !hasRateForProduct()` é o teste mínimo suficiente.
- **Warm-up global** (flag booleana `isWarmedUp` após primeiro refresh de qualquer produto).
  Rejeitado: se o refresh do produto A sucede mas o do produto B falha, B seria liberado
  como fail-open — exatamente o gap que o guard visa fechar. Granularidade per-product
  via `cache.containsKey` é O(1) e elimina essa brecha.
- **Tornar `maxBookSlippageBps` também override no DB via `pair_configs`**. Fica como
  evolução futura; a prop YAML atende o caso atual sem mudar migrations.

### Invariantes preservadas

- **Fim da Ilusão do Mid-Price**: nenhum cálculo novo usa mid; todos os guards agem sobre
  VWAP e profundidade real do book.
- **Zero Fee Leakage**: mudanças não tocam `HedgedExecutionService.executePairHedgedTrade`
  — o espelhamento via `dexResult.actualOutputAmount` permanece intocado.
- **Zero Legging Risk**: nenhum caminho novo chama a CEX sem confirmação DEX.
- **Hot-Path Livre de I/O**: os guards consultam `PairConfig` (imutável, carregado no
  startup) e flags volatile em memória — sem RPC, DB ou HTTP no hot-path.

### Consequências

- **Positivas**: pares altcoins deixam de ser artificialmente rejeitados por `NO_LIQUIDITY`;
  PERP não entra cego pós-boot; liquidação menos provável com buffer de 1.2×; guard de
  funding pode ser calibrado por volatilidade real do par.
- **Neutras**: todos os defaults preservam semântica anterior — pares existentes continuam
  operando sem configuração adicional.
- **Negativas / risco residual**: fail-closed bloqueia trades PERP para cada produto até
  o primeiro refresh bem-sucedido (~60s pós-boot). Aceito — bloquear é mais seguro que
  abrir cego. O log `[FUNDING-RATE] Cache aquecido para X:Y` sinaliza a transição por produto.

### Testes

- `ArbEngineInvariantTest`:
  - `PERP trade executado quando produto nao registrado retorna null fail-open`.
  - `PERP trade bloqueado quando cache frio per-product e produto registrado fail-closed`.
  - `PERP trade bloqueado quando cache aquecido para outro produto mas frio para este` (granularidade per-product).
  - `should_skipSelfArbRisk_when_tradeSizeExceedsBookDepthRatio` (self-arb guard).
- Testes existentes (`PerpArbEngineInvariantTest`, `ExitEngineServiceInvariantTest`,
  `AltArbEngineHftGuardsInvariantTest`) continuam passando — defaults preservam semântica.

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
