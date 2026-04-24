# Relatório e plano — Redução de consumo RPC (Chainstack)

**Status:** Aceito — implementado em 2026-04-23. **Data original:** 2026-04-22. **Escopo:** `arb-monitor`, `arb-core`, `arb-engine`, `arb-app`.
**Branch de execução:** `claude/execute-rpc-cost-plan-13xq6` (todas as mudanças P0+P1+P2 num único PR com commits atômicos).

---

## 1. Sumário executivo

Diagnóstico e plano de ação para reduzir em ~25× o consumo de Request Units (RU) do
Chainstack, observado em ~27 req/s durante operação em shadow mode — ~24× acima do
orçamento sustentado do plano Developer (grátis). A causa dominante é uma assinatura
`eth_subscribe` do `WalletStateFeed` que recebe **toda** transferência ERC-20 dos tokens
monitorados, não apenas as envolvendo a carteira. Três correções P0 concentram ~95% do ganho.

---

## 2. Contexto

### 2.1 Orçamento Chainstack — plano Developer (free)

| Métrica | Valor |
|---|---|
| Request Units por mês | 3.000.000 RU |
| Teto de RPS | 25 req/s |
| Orçamento sustentado | ~1,15 req/s (3 M ÷ 30 dias ÷ 86 400 s) |
| Custo por chamada standard | 1 RU |
| Custo por `eth_subscription` entregue | 1 RU (cada notificação) |

### 2.2 Observação de produção (shadow mode)

- Usuário reportou ~5 000 RPC em <3 min → **~27 req/s**, acima do teto de burst.
- Ao ritmo atual, o quota mensal expira em ~30 h (1,2 dia).

### 2.3 Configuração do ambiente analisado

- 5 pares habilitados na tabela `pair_configs` (todos `UNISWAP_V3`):
  `AAVE/USDC`, `CBBTC/USDC`, `ETH/USDC` (tick 500 ms), `LINK/USDC`, `VIRTUAL/USDC`.
- Feature flags em shadow mode: `execution_enabled=false`, `perp_enabled=true`, `spot_enabled=false`.
- `BASE_RPC_URL` → Chainstack (leituras + WS). `DISPATCH_RPC_URL` → MEV Blocker (envios + receipts).

---

## 3. Mapa de chamadas RPC por origem

### 3.1 WebSocket (origem da sobrecarga)

| Feed | Arquivo | Filtro atual | Problema |
|---|---|---|---|
| `UniswapDexPriceFeed` | `arb-monitor/.../UniswapDexPriceFeed.kt:138` | `eth_subscribe logs` no **V4 PoolManager** `0x498581ff…`, topics=[Swap, poolIds V4] | Todos os pares ativos são V3; V3 emite Swap em cada pool, não no PoolManager. Subscrição ativa sem nunca receber evento útil |
| `WalletStateFeed` | `arb-monitor/.../WalletStateFeed.kt:120-125` | `eth_subscribe logs` com `address=[6 tokens]`, `topics=[Transfer]` **sem filtro de from/to** | Recebe toda transferência ERC-20 global desses tokens; USDC sozinho produz 30–80 eventos/bloco na Base (≈1 000–2 400/min). Filtro por wallet é feito no handler, mas Chainstack **já cobrou cada notificação** |

Empiricamente, em ~90 s de execução, o `WALLET-FEED` fez 3 ciclos de
`connect → ping sem pong → reconnect`, cada um disparando novo `eth_subscribe`.

### 3.2 Hot-path por tick (5 engines em paralelo)

Fluxo em `BaseArbEngine.evaluate()` — com caches de 30 s:

1. `dexFeed.latestPriceFor(pair)` retorna null para V3 → `fetchRpcDexPriceCached()` (TTL 30 s).
2. `refreshLiquidityIfStale()` TTL 30 s → `fetchPoolLiquidityForPair`.
3. `pairInventory.getEthBalance()` TTL 30 s → `eth_getBalance`.
4. `gasPriceOracle.fetchEip1559Params()` TTL 30 s → `eth_getBlockByNumber` + `eth_maxPriorityFeePerGas`.

**Custo por par por refresh (a cada 30 s):**

| Par | eth_calls por refresh |
|---|---|
| V3 | 7 (2 price + 2 liquidity + 1 ETH + 2 gas) |
| V4 | 5 (1 price + 1 liquidity + 1 ETH + 2 gas) |

V3 custa mais porque `UniswapV3DexAdapter.resolvePoolAddress` (`arb-core/.../UniswapV3DexAdapter.kt:385-398`)
faz um `factory.getPool(...)` sem cache antes de cada `fetchPrice` ou `fetchLiquidity`.

Com 5 pares V3 ativos: **35 RPC / 30 s ≈ 1,17 req/s**. Tick curto de ETH/USDC (500 ms) não multiplica o custo — os caches absorvem.

### 3.3 Jobs periódicos

| Job | Arquivo | Intervalo | RPC por execução |
|---|---|---|---|
| `ExitEngineService` | `arb-core/exit/ExitEngineService.kt:92` | 5 s | `fetchDexPrice` por posição aberta = 2 `eth_call` (V3) **sem cache** + 1 gas |
| `OrphanWatchdogService` | `arb-core/execution/OrphanWatchdogService.kt:52` | 60 s | Baixo |
| `RebalanceService` | `arb-core/rebalance/RebalanceService.kt:49` | 300 s | Baixo |
| `TradingStateManager` | `arb-core/service/TradingStateManager.kt:56` | 1 s | 0 blockchain |
| `DiagnosticHeartbeat` | `arb-monitor/.../DiagnosticHeartbeat.kt:61` | 10 s | 0 blockchain |
| `CexAccountHealthService` | `arb-cex/.../CexAccountHealthService.kt:106` | 30 s | 0 blockchain |
| `CexFundingRateService` | `arb-cex/.../CexFundingRateService.kt:86` | 60 s | 0 blockchain |

---

## 4. Diagnóstico — onde estão os ~27 req/s

| Fonte | Estimativa (RU/s) |
|---|---|
| `WalletStateFeed` (Transfers globais de 6 tokens) | **~20–40** ← causa raiz |
| Hot-path das 5 engines (refresh a cada 30 s) | 1,2 |
| `ExitEngineService` com N posições open | 0,4·N |
| Reconexões WS por ping/pong timeout | picos periódicos |
| `UniswapDexPriceFeed` (subscrito em V4 sem pares V4 ativos) | 0 úteis, mantém slot e reconecta |

---

## 5. Plano de ação

Priorização por razão impacto/risco.

### 🔴 P0 — Filtrar `WalletStateFeed` por wallet no `eth_subscribe`

**Arquivo:** `arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/WalletStateFeed.kt:115-127`.

Estratégia recomendada — **duas subscrições** (suporte universal em Chainstack/QuickNode/Alchemy):

```kotlin
// Subscrição 1 — outbound (from = wallet)
"topics" to listOf(TRANSFER_EVENT_HASH, paddedWallet, null)

// Subscrição 2 — inbound (to = wallet)
"topics" to listOf(TRANSFER_EVENT_HASH, null, paddedWallet)
```

Alternativa — subscrição única com arrays em cada posição indexada; verificar
compatibilidade com Chainstack antes de adotar.

**Impacto estimado:** redução de ~99% das notificações de Transfer (de milhares/min para <1/min).
O handler em `onMessage` pode remover o filtro manual `from == paddedWallet || to == paddedWallet` após a mudança.

### 🔴 P0 — Desligar `UniswapDexPriceFeed` enquanto não houver pares V4

**Arquivo:** `arb-app/src/main/kotlin/com/uniswap/lab/app/config/PairEngineConfig.kt:233`.

Na chamada `dexFeed.registerPairs(activePairs)`:

- Passar apenas pares com `dexProtocol == UNISWAP_V4` para o feed.
- Se a lista filtrada ficar vazia, não chamar `connect()` — evita slot WS ocioso e reconexões.

**Follow-up (não bloqueia P0):** estender o feed para assinar também Swap events de
pools V3 individuais (`eth_subscribe logs address=[poolAddress] topics=[SwapV3Sig]`),
eliminando o fallback RPC de 30 s dos 5 pares V3.

### 🔴 P0 — Estabilizar keep-alive do WebSocket Chainstack

**Arquivo:** `arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/WalletStateFeed.kt:75`.

Hoje: `pingInterval(20, TimeUnit.SECONDS)` está disparando timeout de pong a cada ~35 s no
endpoint Chainstack. `UniswapDexPriceFeed` usa 10 s e parece estável.

Três opções, do mais simples ao mais robusto:

1. Aumentar para 30–45 s.
2. Desligar ping do OkHttp (`pingInterval(0, ...)`) e confiar em TCP keep-alive.
3. Enviar heartbeat JSON-RPC aplicativo (`{"id":…,"method":"net_version"}`) a cada 25 s.

Cada reconexão atual consome 1 eth_subscribe. Estabilizar elimina ~1–3 RU/min de ruído.

### 🟡 P1 — Cachear `UniswapV3DexAdapter.resolvePoolAddress`

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/execution/UniswapV3DexAdapter.kt:385-398`.

A tripla `(tokenA, tokenB, fee)` é imutável — a factory é determinística. Trocar por
`ConcurrentHashMap` populado pela `discoverPool` já chamada em
`PairEngineConfig.validateActivePairPools`. Corta ~50% das chamadas do hot-path V3
(cada `fetchPrice`/`fetchLiquidity` deixa de fazer `factory.getPool`).

### 🟡 P1 — Cachear preço DEX no `ExitEngineService`

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/exit/ExitEngineService.kt:271,371,433,495`.

Hoje `fetchDexPrice(pair)` é chamado a cada tick (5 s) por posição aberta, sem TTL.
Reusar o TTL de 30 s do engine (`RPC_DEX_PRICE_TTL_MS`) ou injetar o cache existente
do `BaseArbEngine`.

### 🟡 P1 — Aumentar TTLs onde é seguro

Com `WalletStateFeed` invalidando saldos em tempo real, os TTLs podem crescer:

| Constante | Arquivo | Atual | Proposto |
|---|---|---|---|
| `LIQUIDITY_TTL_MS` | `BaseArbEngine.kt:133` | 30 s | 60 s |
| `RPC_DEX_PRICE_TTL_MS` | `BaseArbEngine.kt:139` | 30 s | 60 s |
| `ETH_BALANCE_TTL_MS` | `PairInventoryService.kt:48` | 30 s | 120 s |
| `ETH_BALANCE_CACHE_TTL_MS` | `WalletManager.kt:70` | 30 s | 120 s |
| `ERC20_BALANCE_CACHE_TTL_MS` | `WalletManager.kt:73` | 90 s | 180 s |

### 🟢 P2 — Suprimir jobs redundantes em shadow mode

- `ExitEngineService.evaluate` lê DEX para decidir saídas de `SHADOW_OPEN`; aplicar TTL
  maior (60–120 s) ou pular pares sem posições open.

---

## 6. Estimativa de ganho combinada

| Estágio | Req/s esperado |
|---|---|
| Hoje | ~27 |
| Pós-P0 (WalletStateFeed filtrado + DexFeed desligado p/ V3 + ping estável) | ~1,3 |
| Pós-P1 (resolvePoolAddress cache + ExitEngine TTL + TTLs subidos) | ~0,5 |

Target: ficar < 0,7 req/s sustentado → consumo mensal ~1,8 M RU, dentro do plano grátis
com margem para um par V4 futuro.

---

## 7. Matriz de testes obrigatória

Em linha com **CLAUDE.md §5**, cobrir os três eixos operacionais. Todos usam MockK e
rodam em RAM (proibido I/O real).

### 7.1 `WalletStateFeedSubscriptionTest` (novo — `arb-monitor/src/test`)

- `should_subscribe_with_wallet_topic_filter_when_connecting`
  - Valida que o JSON enviado em `onOpen` contém a wallet (padded 32 bytes) em `topics[1]` OU `topics[2]`, não apenas `topics[0]=TRANSFER_HASH`.
- `should_ignore_transfer_notification_when_wallet_not_in_from_or_to`
  - Cobertura defensiva do handler: mesmo após filtro server-side, rejeitar eventos que cheguem sem a wallet (robustez contra reconfiguração futura).
- `should_invalidate_cache_when_transfer_inbound_to_wallet`
- `should_invalidate_cache_when_transfer_outbound_from_wallet`

### 7.2 `UniswapDexPriceFeedRegistrationTest` (novo)

- `should_not_connect_when_no_v4_pairs_registered`
- `should_connect_only_with_v4_pair_ids_when_v3_pairs_present`
- `should_stay_disconnected_when_register_pairs_called_with_empty_list`

### 7.3 `UniswapV3DexAdapterPoolCacheTest` (novo)

- `should_reuse_cached_pool_address_across_fetch_price_calls`
  - Primeira invocação faz 2 eth_call (`factory.getPool` + `slot0`). Segunda: apenas `slot0`.
- `should_cache_per_fee_tier_independently`
- `should_evict_cache_entry_when_factory_returns_zero_address`

### 7.4 `ExitEngineServicePriceCacheTest` (novo)

- `should_reuse_cached_dex_price_within_ttl_window`
  - Duas chamadas dentro de 30 s → 1 `fetchDexPrice` observado.
- `should_refetch_after_ttl_expiration`

### 7.5 Matriz de invariantes — eixos a cobrir nos testes existentes

| Teste existente | Novo caso a adicionar |
|---|---|
| `ArbEngineInvariantTest` | `should_not_call_fetchDexPrice_when_cache_warm_v3` (V3 + SPOT + Binance) |
| `AltArbEngineInvariantTest` | Análogo para pares ERC-20 |
| `HedgedExecutionServiceInvariantTest` | `should_reuse_preloadedSqrtPrice_when_provided` (já existe — estender para V3) |

### 7.6 Testes de integração (Testcontainers)

- Nenhum novo obrigatório. As mudanças são puramente em caches e filtros de WS; cobertura
  unitária com MockK é suficiente. `PriceFeedCheck` integração no startup já exercita o
  fluxo real.

---

## 8. Riscos e reversibilidade

| Risco | Mitigação |
|---|---|
| Filtro WS mais estrito perder eventos legítimos | Teste `should_ignore_transfer_notification_when_wallet_not_in_from_or_to` + guard client-side preservado até validação em produção |
| Desligar `UniswapDexPriceFeed` quando V4 voltar | Feature flag por protocolo em `PairConfig`; ao habilitar um par V4, o feed religa sozinho via `registerPairs` |
| Cache de `resolvePoolAddress` ficar stale (factory nova, impossível hoje) | `@Scheduled` diário para limpar cache, ou invalidar no mesmo ciclo de `StartupHealthCheck` |
| TTLs maiores em saldos sem WS | Preservar fallback: se `WalletStateFeed` estiver desconectado >60 s, `WalletManager` volta ao TTL curto (flag observada no health check) |

---

## 9. Rollout recomendado

Três PRs, atômicos:

1. **`fix(wallet-feed): scope Transfer subscription to wallet`** + **`fix(dex-feed): skip subscription when all pairs are V3`** + **`fix(wallet-feed): tune WS ping interval`**.
   Captura ~95% do ganho sozinho.
2. **`refactor(uniswap-v3): cache factory.getPool resolution on startup`** + **`refactor(exit-engine): reuse engine DEX price cache`**.
   Adiciona ~30% do remanescente.
3. **`chore(config): raise read-cache TTLs and expose via YAML`** + atualização deste ADR para status "Aceito".

Cada PR deve:
- Rodar `./gradlew build` e `./gradlew test` localmente antes do merge.
- Atualizar `README.md` e `docs/architecture.md` quando as alterações afetarem diagrama de fluxo (P0 e P1 afetam — `WalletStateFeed` e `UniswapDexPriceFeed` estão no diagrama).
- Incluir medição antes/depois de req/s via dashboard Chainstack, anexada à descrição do PR.

---

## 10. Bug adjacente identificado durante a análise (fora de escopo deste doc)

Ciclo de beans Spring na branch `claude/analyze-cex-leverage-strategy-3201c`
(commits `70d69fd` e `f6d7552` de 2026-04-22):

```
pairEngineConfig → perpMarginHealthCheck → cexAccountHealthService → cexClientRegistry (@Bean em pairEngineConfig)
```

Impede startup mesmo com `spring.main.allow-circular-references=true`. Será corrigido
em PR separado na própria branch `claude/analyze-cex-leverage-strategy-3201c` — não é
pré-requisito para este plano de redução de RPC, mas precisa ser resolvido antes de
qualquer deploy das mudanças aqui propostas.
