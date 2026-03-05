# arb-engine — Motor de Arbitragem CEX/DEX

Motor de arbitragem **delta-neutro** escrito em **Kotlin + Spring Boot 3**, operando sobre **Uniswap V4 na Base mainnet**. Captura o spread entre o preço Coinbase (CEX) e pools V4 no PoolManager (DEX) executando ambas as pernas simultaneamente — sem acúmulo direcional de inventário.

Suporta o par principal **ETH/USDC** (loop event-driven + polling 500 ms) e pares alternativos de **altcoins** configuráveis via YAML (cbBTC, UNI, MORPHO, AERO, etc.). Todos os pares — ETH e altcoins — recebem preços DEX via **WebSocket event-driven** (`eth_subscribe`), sem polling HTTP.

---

## Sumário

1. [Como funciona](#1-como-funciona)
2. [Arquitetura de módulos](#2-arquitetura-de-módulos)
3. [Componentes](#3-componentes)
4. [HedgeJournal — proteção contra crash](#4-hedgejournal--proteção-contra-crash)
5. [Configuração](#5-configuração)
6. [Multi-par (altcoins)](#6-multi-par-altcoins)
7. [Auto-rebalance CEX](#7-auto-rebalance-cex)
8. [Perfis de estratégia](#8-perfis-de-estratégia)
9. [Loop de arbitragem](#9-loop-de-arbitragem)
10. [Stack técnica](#10-stack-técnica)
11. [Glossário](#11-glossário)

---

## 1. Como funciona

O bot opera em modo **hedge dual-leg**: cada oportunidade detectada dispara duas ordens de forma simultânea, neutralizando a exposição direcional ao preço do ativo.

```
cexPrice > dexPrice  →  DEX_BUY  + CEX SELL
                         compra no DEX      |   vende na CEX
                         (DEX está barato)

dexPrice > cexPrice  →  DEX_SELL + CEX BUY
                         vende no DEX       |   compra na CEX
                         (DEX está caro)
```

O lucro é o spread travado entre os dois preços, menos pool fee DEX, custo de gás e taxa CEX. O portfolio permanece neutro após cada par de trades.

---

## 2. Arquitetura de módulos

```
arb-domain
    └── arb-core
            └── arb-monitor
                    ├── arb-engine-eth   ← EthArbEngine (ETH/USDC, 500 ms)
                    │                      ArbEngine (multi-par genérico)
                    └── arb-engine-alt   ← AltArbEngine (stub)
                                └── arb-app
```

| Módulo | Responsabilidade |
|---|---|
| `arb-domain` | Modelos puros sem framework: `TradeEvent`, `TradeMetrics`, `TradeContext`, `TradeError`, `TradeDirection`, `PairConfig`, `TokenDescriptor` |
| `arb-core` | Infraestrutura: execução on-chain, hedge CEX/DEX, inventário, métricas, dashboard, Telegram |
| `arb-monitor` | Feeds de mercado: WebSocket Coinbase (CEX), `eth_subscribe` Swap events (DEX), heartbeat |
| `arb-engine-eth` | `EthArbEngine` (par ETH/USDC) e `ArbEngine` (motor genérico multi-par) |
| `arb-engine-alt` | `AltArbEngine` — stub para extensão futura |
| `arb-app` | Entrypoint Spring Boot + `PairEngineConfig` (factory de engines altcoin) |

> `arb-domain` não tem dependências de runtime — único módulo framework-agnostic.

---

## 3. Componentes

### `TradeDirection` (arb-domain)

Enum que representa a direção da perna DEX. Substitui strings mágicas "BUY"/"SELL" em toda a interface de execução.

| Valor | Ação DEX | Ação CEX | Sinal de mercado |
|---|---|---|---|
| `DEX_BUY` | Compra token base (USDC → base) | Vende token base | cexPrice > dexPrice |
| `DEX_SELL` | Vende token base (base → USDC) | Compra token base | dexPrice > cexPrice |

```kotlin
direction.label       // "BUY" ou "SELL" — para logs e telemetria
direction.zeroForOne  // booleano para calldata Uniswap
direction.cexSide     // lado oposto para a perna Coinbase
TradeDirection.from(cexPrice, dexPrice) // factory a partir dos preços
```

---

### `EthArbEngine` (arb-engine-eth)

Orquestrador do par ETH/USDC. Loop event-driven acionado por eventos de Swap na pool V4 com fallback de polling a cada 500 ms. Fluxo de cada ciclo:

1. Lê saldo ETH + preços CEX (WebSocket, em memória) e DEX (cache de eventos)
2. Calcula spread e determina direção via `TradeDirection.from()`
3. Filtra: saldo mínimo DEX, `spread > dynamicFloor`, `netProfit > minNetProfitUsd`
4. Verifica saldo CEX suficiente para a perna oposta
5. Valida saldo DEX pré-trade via `ExecutionService.checkTradeBalance()`
6. Guard: busca preço DEX fresco — cancela se spread expirou ou inverteu
7. Executa hedge via `HedgedExecutionService.executeHedgedTrade()`

**Toggle:** `arbitrage.eth-usdc.enabled: false` desativa o engine sem afetar altcoins (padrão: `true`).

**Proteções:**
- `GAS_RESERVE_ETH` = 0,010 ETH — DEX_SELL bloqueado se saldo ficaria abaixo disso
- Kill-switch: cooldown de N min após K reverts consecutivos
- Cooldown pós-trade: configurável via `arbitrage.cooldown-between-trades-ms` (padrão 3 s)

---

### `ArbEngine` (arb-engine-eth)

Motor genérico para pares altcoin (LINK/USDC, cbETH/USDC, AERO/USDC, etc.). Espelha o `EthArbEngine` mas é parametrizado por `PairConfig` — tokens, pool V4, produto CEX e limites operacionais são todos configuráveis via YAML.

**Diferenças em relação ao `EthArbEngine`:**
- Não é um `@Service` Spring — instanciado programaticamente pelo `PairEngineConfig`
- **Preço DEX via WebSocket** — hot-path lê do cache `UniswapDexPriceFeed.latestPriceFor(pair)` (zero `eth_call`); fallback automático para RPC em pools de baixa atividade
- Tick configurável por par (`tick-interval-ms`; padrão: 2000 ms)
- Decimais do token base variáveis (18 para a maioria; 8 para cbBTC, etc.)
- USDC compartilhado via `SharedUsdcReserve` — pool atômica entre todos os pares ativos
- Estado isolado por instância (kill-switch e cooldown independentes por par)
- **Impacto de preço em tempo real** — lê a liquidez ativa da pool V4 via `StateView.getLiquidity()` a cada 30 s e usa a fórmula de reservas virtuais para calcular o impacto exato do trade (ver [Impacto de preço em tempo real](#impacto-de-preço-em-tempo-real))

#### Impacto de preço em tempo real

O `ArbEngine` consulta a liquidez ativa (`uint128 L`) da pool V4 a cada 30 s via `ExecutionService.fetchPoolLiquidity()` e calcula o impacto de primeira ordem usando a fórmula de reservas virtuais do Uniswap V3/V4:

```
vReserve0 = L / √priceRaw        (reserva virtual do token 0)
vReserve1 = L × √priceRaw        (reserva virtual do token 1)

impact = amountIn_raw / vReserve_gasto
```

Esse valor é incorporado ao filtro de P&L como `priceImpactCostUsd`, evitando trades que pareciam lucrativos mas consumiam margem em pools com pouca liquidez. Se a consulta RPC falhar, usa o valor configurado em `price-impact-est-pct` como fallback conservador.

---

### `PairConfig` (arb-domain)

Modelo imutável que centraliza todos os parâmetros de um par:

| Campo | Descrição |
|---|---|
| `baseToken` / `quoteToken` | Endereço, símbolo e decimais de cada token |
| `poolFee` / `poolTickSpacing` | Fee tier da pool V4 (ex: 500 = 0,05%, 3000 = 0,3%) |
| `cexTradingProductId` | Produto para colocar ordens (ex: `"LINK-USDC"`) |
| `cexPriceFeedProductId` | Produto para leitura de preço no WebSocket (ex: `"LINK-USD"`) |
| `gasReserveEth` | ETH mínimo a preservar para gás |
| `minQuoteToBuy` | USDC mínimo na DEX para disparar DEX_BUY |
| `tradeSizeUsd` | Tamanho fixo em USD por trade (opcional — ver [Multi-par](#6-multi-par-altcoins)) |
| `tickIntervalMs` | Intervalo entre avaliações (ms) |
| `minNetProfitUsd` | Piso de lucro líquido por trade em USD — substitui o valor do perfil global para este par |
| `priceImpactEstPct` | Estimativa de impacto de preço como fallback (padrão 0,05%) — usado quando RPC falha |
| `enabled` | Toggle de ativação |

---

### `PairInventoryService` e `SharedUsdcReserve` (arb-core)

`PairInventoryService` gerencia saldos para um par específico. `SharedUsdcReserve` é um singleton thread-safe que representa o pool de USDC compartilhado entre todos os engines de altcoin — evita que dois engines compitam pelo mesmo USDC com `reserve()` / `release()` atômicos via CAS.

---

### `HedgedExecutionService` (arb-core)

Coordena as duas pernas minimizando a janela de exposição:

```
1. Grava entrada pendente no HedgeJournal (filled=false) ← NOVO
2. Submete perna DEX em thread background (retorna imediatamente)
3. Executa ordem CEX a mercado (IOC, ~100–200 ms)
4. Aguarda confirmação DEX (até 30 s)
5. Retry CEX se falhou (3×, backoff 100/300/900 ms)
6. Atualiza journal para filled=true após fill confirmado ← NOVO

Falha DEX + CEX preenchida  →  reverte posição CEX automaticamente → journal.clear()
DEX ok + CEX não preenchida →  alerta HEDGE_SPLIT_FILL via Telegram
Ambas ok                    →  journal.clear() + refresh saldos
```

A reconciliação de entradas órfãs no startup é detalhada na [seção 4](#4-hedgejournal--proteção-contra-crash).

---

### `ExecutionService` (arb-core)

Execução on-chain da perna DEX.

| Método | Descrição |
|---|---|
| `executeTrade(direction, ...)` | Simulação via `eth_call` → dispatch → polling de receipt (15× 2 s) |
| `checkTradeBalance(direction, ...)` | Valida saldo, allowance e reserva de gás pré-trade |
| `fetchDexPrice(pair)` | Preço DEX via `StateView.getSlot0(poolId)` — decodifica `sqrtPriceX96` |
| `fetchPoolLiquidity(pair)` | Lê `uint128 L` (liquidez ativa) via `StateView.getLiquidity(poolId)` — usado pelo `ArbEngine` para calcular impacto em tempo real |
| `discoverActivePool(pair)` | Descobre o fee tier real da pool V4 on-chain (startup) |
| `withRetry(label, ...)` | Wrapper de resiliência: 3 tentativas, backoff 200 ms |

---

### `CoinbaseTradeClient` (arb-core/exchange)

REST client para a **Coinbase Advanced Trade API v3**.

- **Autenticação CDP (JWT ES256):** chave EC P-256, header `Authorization: Bearer <jwt>`. O JWT carrega `kid`, `iss="cdp"`, `exp=now+120` e `uri="METHOD api.coinbase.com/path"`.
- Ordens a mercado IOC (`market_market_ioc`)
- Polling de preenchimento com até 5 tentativas (200 ms entre cada)
- `getAccountBalance()` para leitura de saldos
- `getTakerFeeRate()` — consulta a taxa real de taker na conta via `/transaction_summary` e retorna como `BigDecimal` (ex: `0.006` para 0,6%)

> **Produto de trading:** `ETH-USDC`, `LINK-USDC`, etc. (pares USDC, não USD fiat).

---

### `CexInventoryService` (arb-core/exchange)

Cache de saldos Coinbase, atualizado após cada trade e a cada 60 s via scheduler. Expõe `fetchTakerFeeRate()` que delega para `CoinbaseTradeClient.getTakerFeeRate()`.

---

### `StartupHealthCheck` (arb-engine-eth)

Validações executadas antes do loop principal do `EthArbEngine`:

| Verificação | Descrição |
|---|---|
| `checkWallet()` | Confirma que a carteira tem ETH suficiente para gás |
| `checkAllowance()` | Aprova `MAX_UINT256` para o Router se necessário |
| `checkCexConnectivity()` | Verifica credenciais Coinbase fazendo uma leitura de saldo |
| `checkTakerFee()` | **Novo** — compara a taxa configurada (`coinbase.taker-fee-pct`) com a taxa real da conta via `/transaction_summary`. Emite aviso se a diferença for ≥ 0,1 pp, para evitar que um tier errado cause cálculos de P&L incorretos |

---

### `RebalanceService` (arb-core/engine)

Rotina agendada que detecta desequilíbrios no portfólio CEX de cada par altcoin e os corrige com uma ordem de mercado pura — sem perna DEX, sem gás.

**Problema resolvido:** a cada trade hedge, o fill do lado CEX raramente é idêntico ao fill DEX (diferenças de tamanho, fee e slippage). Ao longo do tempo esse delta acumula: em mercados com tendência, o bot pode esgotar USDC ou acumular excessivamente o token base na Coinbase, travando futuros trades por falta de saldo.

**Ciclo de vida:**

```
A cada check-interval-ms (padrão 5 min):
  Para cada par ativo com rebalance configurado:
    1. refreshBaseBalance(symbol)     → saldo base fresco via REST
    2. getBestBidAsk(productId)       → mid-price (bid+ask)/2
    3. currentBasePct = (base × mid) / (base × mid + USDC)
    4. Se |currentBasePct - target| > threshold:
         deviation > 0 → SELL base → recupera USDC
         deviation < 0 → BUY  base → usa USDC disponível
    5. Notificação Telegram (REBALANCE_SELL / REBALANCE_BUY)
    6. refreshBaseBalance + refreshBalances (pós-ordem)
```

**Casos cobertos:**

| Cenário | Ação |
|---|---|
| Muitos CEX_BUY → base acumula | SELL base, recupera USDC |
| Muitos CEX_SELL → USDC esgota | BUY base com USDC disponível |
| Portfólio equilibrado (desvio ≤ threshold) | Nenhuma ação |
| Preço indisponível na Coinbase | Log warn + skip |
| Par sem `rebalance-target-base-pct` | Ignorado pelo scheduler |
| Falha na ordem CEX | Log error (via `runCatching`) |

Detalhes de configuração na [seção 7](#7-auto-rebalance-cex).

---

### `InventoryService` (arb-core)

| Método / Constante | Descrição |
|---|---|
| `refreshBalances()` | Leitura atômica ETH + USDC com cache via `@Volatile` |
| `snapshot()` | `InventorySnapshot` imutável para delta pós-trade sem RPC extra |
| `calculateDynamicMinSpread(tradeSizeUsd, gasCostUsd, poolFeeUsd, cexFeeUsd)` | Floor dinâmico que incorpora todas as taxas |
| `MIN_SPREAD_PCT` | 0,15% — fallback quando `tradeSizeUsd ≤ 0` |

---

### `CoinbasePriceFeed` (arb-monitor)

WebSocket para `wss://ws-feed.exchange.coinbase.com`. Preços CEX armazenados em `AtomicReference` — zero RPC no hot-path.

- **Reconnect automático** — backoff exponencial (5 s → 10 s → 20 s → máx 60 s)
- **Stale guard** — `getLatestPrice()` retorna `null` se o último tick tem mais de 30 s

---

### `UniswapDexPriceFeed` (arb-monitor)

Assina eventos `Swap` via `eth_subscribe` WebSocket. Atualiza cache de preço DEX com zero `eth_call` no hot-path.

- **Multi-pool:** um único `eth_subscribe` cobre ETH/USDC + todos os pares alt ativos, usando filtro OR em `topics[1]` (poolId). Cada swap recebido é roteado pelo poolId para o par correto.
- `registerAltPairs(pairs)` — chamado pelo `PairEngineConfig` no startup; reconecta o WebSocket incluindo os novos pool IDs.
- `latestPriceFor(pair)` — preço do par alt em cache; retorna `null` se nenhum swap foi recebido ainda (pool nova ou de baixa atividade), permitindo fallback RPC no `ArbEngine`.
- **Fórmula genérica:** decodifica `sqrtPriceX96` com `pair.baseIsToken0` + `pair.decimalAdjustment` para calcular o preço humano correto para qualquer par.
- **Reconnect automático** — backoff exponencial (5 s → máx 60 s) após falha de rede.

---

### `ArbitrageMetrics` e `DashboardTUI` (arb-core)

Métricas thread-safe via `AtomicLong` / `AtomicReference`. O `DashboardTUI` exibe no terminal: trades, latência, modo `HEDGE / PERFIL`, P&L acumulado/último, patrimônio DEX, gas tank e saldos CEX.

---

## 4. HedgeJournal — proteção contra crash

### O problema: janela de corrida entre fill e persistência

Antes da implementação atual, o journal era gravado **após** `placeMarketOrder()` retornar. Existia uma janela de corrida crítica:

```
placeMarketOrder()  ←── ordem aceita e preenchida pela Coinbase
        ↓
[processo morre aqui — kill -9, OOM, queda de energia]
        ↓
journal.write(...)  ←── NUNCA EXECUTADO
```

Nesse cenário, o processo reiniciava com o journal vazio. A posição CEX estava aberta sem cobertura DEX, expondo o portfolio a risco direcional indefinido.

---

### A solução: entrada pendente pré-ordem

A correção introduz um **ciclo de vida de dois estágios** no journal:

```
journal.write(pending, filled=false)   ← ANTES da ordem  (clientOrderId gravado)
        ↓
cex.placeMarketOrder(clientOrderId)
        ↓
journal.write(filled=true, cexOrderId) ← APÓS fill confirmado
        ↓
DEX confirma → journal.clear()         ← sucesso
  (ou)
DEX falha → reversão CEX → journal.clear()
```

O `clientOrderId` é um UUID local gerado pelo bot antes de qualquer chamada à Coinbase. Como a API aceita ordens idempotentes por `client_order_id`, esse UUID permite consultar se uma ordem específica foi preenchida — mesmo que a confirmação local nunca tenha sido persistida.

---

### Estrutura do JournalEntry

```kotlin
data class JournalEntry(
    val clientOrderId: String,       // UUID gerado localmente — permite reconciliação
    val cexTradingProductId: String, // ex: "ETH-USDC"
    val cexSide: String,             // "BUY" ou "SELL"
    val pair: String,                // ex: "ETH/USDC"
    val cexBaseDecimals: Int,        // precisão da Coinbase para o token base
    val approximateSize: BigDecimal, // volume enviado — usado se filledSize=0
    val filled: Boolean = false,     // false=pendente, true=preenchido
    val cexOrderId: String? = null,  // ID da Coinbase — disponível apenas após fill
    val filledSize: BigDecimal = BigDecimal.ZERO,
    val avgFillPrice: BigDecimal = BigDecimal.ZERO,
    val timestamp: Long = ...,
)
```

A anotação `@JsonIgnoreProperties(ignoreUnknown = true)` garante que journals gravados por versões anteriores (sem os novos campos) ainda possam ser lidos sem erro — importante para deploys sem downtime.

---

### Reconciliação no startup: dois ramos

O método `HedgedExecutionService.reconcileOrphanedEntry()` é chamado no startup antes do loop principal. Seu comportamento depende do campo `filled`:

#### Ramo `filled=false` — processo morreu antes ou durante `placeMarketOrder`

```
startup detecta journal com filled=false
        ↓
findFilledOrderForEntry():
  tenta clientOrderId original
  tenta clientOrderId-retry0
  tenta clientOrderId-retry1
  tenta clientOrderId-retry2
        ↓
  ┌─ não encontrado ou status ≠ FILLED
  │   → log "nada a reverter"
  │   → journal.clear()          ← caso: morreu antes da ordem chegar
  │
  └─ encontrado e FILLED
      → reverseOrphanedOrder()   ← caso: morreu durante o fill
      → Telegram HEDGE_ORPHAN_DETECTED + HEDGE_ORPHAN_REVERSED
      → journal.clear()
```

A busca inclui os suffixes `-retry0`, `-retry1`, `-retry2` porque, se o processo morreu durante um retry CEX, o fill pode estar registrado sob uma variante do `clientOrderId` original.

#### Ramo `filled=true` — processo morreu após fill, antes da DEX confirmar

```
startup detecta journal com filled=true e cexOrderId preenchido
        ↓
cex.getOrder(cexOrderId)
        ↓
  ┌─ status ≠ FILLED
  │   → log "nada a reverter"
  │   → journal.clear()
  │
  └─ status = FILLED
      → reverseOrphanedOrder()   ← comportamento anterior mantido
      → Telegram HEDGE_ORPHAN_DETECTED + HEDGE_ORPHAN_REVERSED
      → journal.clear()
```

---

### Cobertura total de cenários

| Cenário | Estado do journal | Ação no startup |
|---|---|---|
| Morre antes de `journal.write(pending)` | vazio | startup limpo ✅ |
| Morre entre `write(pending)` e `placeMarketOrder` | `filled=false` | Coinbase: não encontrado → clear ✅ |
| Morre durante `placeMarketOrder` (sem fill) | `filled=false` | Coinbase: não encontrado → clear ✅ |
| **Morre durante `placeMarketOrder` (com fill)** | `filled=false` | Coinbase: FILLED → reverte ✅ |
| **Morre entre fill e `write(filled=true)`** | `filled=false` | Coinbase: FILLED → reverte ✅ |
| Morre após `write(filled=true)`, antes DEX | `filled=true` | cexOrderId → reverte ✅ |
| Morre após ambas as pernas (clear já chamado) | vazio | startup limpo ✅ |
| Morre durante reversão CEX normal | `filled=true` | tenta reverter novamente ✅ |

Os dois cenários em negrito eram a lacuna da implementação anterior — agora cobertos pela consulta por `clientOrderId`.

---

### Componentes envolvidos

| Arquivo | Mudança |
|---|---|
| `HedgeJournal.kt` | `JournalEntry` reformulada com `clientOrderId`, `approximateSize`, `filled`, `cexOrderId?` opcionais |
| `CoinbaseTradeClient.kt` | Novo método `getOrderByClientId()` — consulta `/orders/historical/batch` por UUID local |
| `HedgedExecutionService.kt` | `journal.write(pending)` antes da ordem; `journal.write(filled=true)` após fill; `reconcileOrphanedEntry()` com dois ramos; helpers `findFilledOrderForEntry()` e `reverseOrphanedOrder()` |

---

### `getOrderByClientId()` — como funciona

A Coinbase Advanced Trade API v3 expõe o endpoint `GET /orders/historical/batch` que aceita o parâmetro `client_order_ids[0]=<uuid>`. O método retorna `CexOrderResult?`:

```kotlin
fun getOrderByClientId(clientOrderId: String): CexOrderResult? {
    // GET /orders/historical/batch?client_order_ids[0]=<uuid>
    // Retorna null se não encontrado ou status ≠ FILLED
    // Retorna CexOrderResult preenchido se FILLED
}
```

Somente ordens com `status = "FILLED"` disparam reversão — `CANCELLED`, `EXPIRED` e `FAILED` resultam em `clear()` sem ação, pois não há posição aberta a reverter.

---

### Configuração do caminho do journal

```yaml
hedge:
  journal:
    path: ./hedge-journal.json   # padrão — pode ser caminho absoluto
```

O arquivo é gravado com `StandardOpenOption.SYNC` para garantir flush imediato ao disco, independente de buffers do SO.

---

## 5. Configuração

### Passo 1: arquivo `.env`

```env
BASE_RPC_URL="sua_url_rpc_base_mainnet"         # https:// ou wss://
WALLET_PK="sua_private_key_hex"
COINBASE_KEY_ID="organizations/{orgId}/apiKeys/{keyId}"  # campo "name" do JSON CDP
COINBASE_PRIVATE_KEY="-----BEGIN EC PRIVATE KEY-----\n...\n-----END EC PRIVATE KEY-----"
TELEGRAM_BOT_TOKEN="token_opcional"
TELEGRAM_CHAT_ID="chat_id_opcional"
```

> As credenciais Coinbase são **obrigatórias**. O bot falha no startup com mensagem clara se ausentes.
>
> Para gerar as chaves: [developer.coinbase.com](https://developer.coinbase.com) → **API Keys → Create** → tipo **CDP** → baixar JSON. Use o campo `"name"` como `COINBASE_KEY_ID` e `"privateKey"` como `COINBASE_PRIVATE_KEY` (manter `\n` escapados numa única linha no `.env`).

### Passo 2: saldo inicial

O bot opera nos dois sentidos — é necessário saldo em **ambos os lados**:

| Lado | Onde | Para quê |
|---|---|---|
| USDC (on-chain) | Carteira DEX (EOA) | Perna DEX_BUY — comprar token no DEX |
| ETH (on-chain) | Carteira DEX (EOA) | Perna DEX_SELL + pagamento de gás |
| USDC | Conta Coinbase | Perna CEX BUY |
| Token base | Conta Coinbase | Perna CEX SELL |

Saldo mínimo sugerido por lado: **$100–200** para que o dynamic floor seja atingido com frequência razoável.

### Passo 3: compilar e executar

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```

**Requisitos:** Java 21+ · Kotlin 2.1.20+

### Parâmetros principais (`application.yml`)

```yaml
arbitrage:
  profile: AGGRESSIVE           # CONSERVATIVE | MODERATE | AGGRESSIVE

  eth-usdc:
    enabled: true               # false → desativa ETH/USDC (altcoins não são afetados)
    pool-fee: 500               # 0.05% — verificar liquidez antes de trocar
    pool-tick-spacing: 10

  cooldown-between-trades-ms: 3000   # pausa pós-trade (ms)
  max-consecutive-reverts: 5
  cooldown-minutes: 5

coinbase:
  taker-fee-pct: 0.0075         # 0.75% Coinbase Intro 2 — ajustar conforme volume
                                 # checkTakerFee() alerta no startup se divergir

hedge:
  min-cex-usd-reserve: 20.00
  min-cex-eth-reserve: 0.005
```

> **`coinbase.taker-fee-pct`** deve refletir o tier real da conta. O `StartupHealthCheck.checkTakerFee()` consulta a Coinbase e emite aviso se a diferença entre o valor configurado e o real for ≥ 0,1 pp.

---

## 6. Multi-par (altcoins)

O bot suporta múltiplos pares além de ETH/USDC. Cada par tem um engine independente, configurável individualmente no YAML.

### Ativando um par

```yaml
arbitrage:
  multi-pair:
    pairs:
      - id: "LINK/USDC"
        enabled: true             # ← mude para true para ativar
        base-token:
          symbol:   "LINK"
          address:  "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e19"
          decimals: 18
        quote-token:
          symbol:   "USDC"
          address:  "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
          decimals: 6
        pool-fee:          3000
        pool-tick-spacing: 60
        cex-trading-product-id:    "LINK-USDC"
        cex-price-feed-product-id: "LINK-USD"
        gas-reserve-eth:       0.010
        min-quote-to-buy:      20.00
        min-cex-quote-reserve: 20.00
        min-cex-base-reserve:  0
        tick-interval-ms:      2000
        # trade-size-usd: 100.00        # opcional — ver abaixo
        # min-net-profit-usd: 0.10      # piso por trade (sobrescreve perfil global)
        # price-impact-est-pct: 0.0035  # fallback de impacto se RPC falhar (0.05% padrão)
```

**`min-net-profit-usd`** — piso de lucro líquido específico para este par (em USD). Quando ausente, usa o valor do perfil global (`CONSERVATIVE/MODERATE/AGGRESSIVE`). Útil para pools com liquidez rasa onde a margem necessária é maior.

**`price-impact-est-pct`** — estimativa de impacto de preço usada como fallback quando a consulta RPC de liquidez falha. O `ArbEngine` tenta calcular o impacto real a cada 30 s; este valor é o mínimo garantido. Pools com baixa liquidez exigem valor maior (ex: AERO = 0,35%).

**Antes de ativar um par:**
1. Confirme que `pool-fee` + `pool-tick-spacing` correspondem à pool V4 real no Base (o startup valida isso on-chain automaticamente).
2. Verifique que `cex-trading-product-id` existe na Advanced Trade API v3.
3. Garanta saldo do token base **e** USDC na carteira DEX e na Coinbase.

### Pares pré-configurados

| Par | Pool fee | Produto CEX | Observação |
|---|---|---|---|
| cbBTC/USDC | 0,01% (fee=100) | CBBTC-USDC | token base 8 decimais, `cex-base-decimals: 6` |
| UNI/USDC | 0,01% (fee=100) | UNI-USDC | fee confirmado on-chain |
| MORPHO/USDC | 0,05% (fee=500) | MORPHO-USDC | — |
| AERO/USDC | 0,01% (fee=100) | AERO-USDC | token nativo da Aerodrome Finance; `cex-base-decimals: 0` (inteiros); `price-impact-est-pct: 0.0035` (pool rasa) |

### Tamanho fixo por trade (`trade-size-usd`)

Por padrão, o tamanho do trade é calculado como `tradeSizeFactor × saldo disponível` (conforme o perfil global). Para controle absoluto, use `trade-size-usd`:

```yaml
- id: "LINK/USDC"
  enabled: true
  trade-size-usd: 100.00   # sempre $100/trade, independente do perfil
```

Comportamento quando definido:
- **DEX_SELL:** converte o valor USD para unidades do token base pelo preço CEX; limitado ao saldo usável.
- **DEX_BUY:** gasta exatamente esse valor em USDC; limitado ao saldo disponível.

> Restrição: `trade-size-usd` deve ser ≥ `min-quote-to-buy` — validado no startup (fail-fast).

### Validação automática de pool no startup

Ao iniciar, o `PairEngineConfig` consulta a `StateView` on-chain para cada par ativo. Se o `pool-fee` no YAML divergir do fee tier real, o startup falha com mensagem de correção:

```
[MULTI-PAR][LINK/USDC] FEE TIER DIVERGENTE —
  YAML: pool-fee=3000 pool-tick-spacing=60 |
  On-chain: pool-fee=500 pool-tick-spacing=10 |
  Preço atual: 14.2300 USDC.
  Corrija o application.yml antes de iniciar.
```

---

## 7. Auto-rebalance CEX

O `RebalanceService` corrige desvios de alocação na Coinbase sem custo de gás — apenas uma ordem de mercado CEX.

### Por que é necessário

O bot opera em modo delta-neutro: cada DEX_BUY é acompanhado de um CEX_SELL, e vice-versa. Na teoria, os fills são simétricos e o portfólio CEX permanece estável. Na prática:

- Fills parciais (split fill)
- Diferenças de precisão decimal (`cex-base-decimals`)
- Slippage assimétrico entre as pernas
- Ordens IOC com fill menor que o esperado

Acumulam um drift. Em mercados com tendência, poucas horas de operação já podem impedir DEX_BUY por falta de USDC ou DEX_SELL por falta de base na CEX.

### Como ativar

Adicione dois campos ao par desejado no `application.yml`:

```yaml
arbitrage:
  multi-pair:
    pairs:
      - id: "AERO/USDC"
        enabled: true
        # ...demais campos...
        rebalance-target-base-pct: 0.50   # alvo: 50% base / 50% USDC
        rebalance-threshold-pct:   0.15   # rebalanceia se desvio > 15 pp
```

**`rebalance-target-base-pct`** — fração do portfólio CEX que deve estar em token base. `0.50` = metade em base, metade em USDC.

**`rebalance-threshold-pct`** — desvio mínimo para disparar ação. `0.15` = o bot só rebalanceia quando a alocação real se afastar mais de 15 pontos percentuais do alvo.

> Sem `rebalance-target-base-pct`, o par é ignorado pelo scheduler — zero overhead para pares que não usam o recurso.

### Intervalo global

```yaml
arbitrage:
  rebalance:
    check-interval-ms: 300000   # verificação a cada 5 min (padrão)
```

Para debug/teste, use `check-interval-ms: 10000` temporariamente e observe os logs `[REBALANCE]`.

### Logs gerados

```
[REBALANCE] AERO/USDC base=850.0000 usdc=42.50 mid=0.87654321 pct=94.6% alvo=50%±15%
[REBALANCE] AERO/USDC SELL 516 AERO (94.6% -> 50%)
[TELEGRAM] Notificação enviada! P&L: $0.00
```

Quando dentro do tolerado:

```
[REBALANCE] AERO/USDC pct=52.3% alvo=50%±15%   ← log DEBUG (não aparece no nível INFO)
```

### Exemplo de cálculo

Portfólio CEX: **900 AERO** × $0,88 = $792 + **$200 USDC** → total $992.
- `currentBasePct` = 792 / 992 = **79,8%**
- `targetBasePct` = 50%, `thresholdPct` = 15%
- Desvio = 79,8% − 50% = **29,8%** → acima do threshold → **SELL**
- `deltaValue` = 792 − 992×0,5 = $296
- `baseToSell` = 296 / 0,88 = **~336 AERO** (arredondado para baixo, 0 decimais)
- Resultado esperado: ~564 AERO × $0,88 + ~$496 USDC → 53% / 47%

---

## 8. Perfis de estratégia

O bot só executa quando o spread supera o **dynamic floor**:

```
dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

| Variável | Referência (Base mainnet) |
|---|---|
| `gasCostUsd` | ~$0,05 (200k gas × 0,1 gwei × preço ETH) |
| `poolFeeUsd` | fee tier × tradeSizeUsd (ex: 0,05% para ETH/USDC) |
| `cexFeeUsd` | `coinbase.taker-fee-pct` × tradeSizeUsd (padrão 0,6%) |
| `minNetProfitUsd` | configurável por perfil |

| Perfil | Tamanho/trade | Min. lucro | Spread mínimo | Frequência |
|---|---|---|---|---|
| `CONSERVATIVE` | 10% do saldo | $0,15 | ~0,70% | Baixa |
| `MODERATE` | 30% do saldo | $0,10 | ~0,47% | Média |
| `AGGRESSIVE` | 40% do saldo | $0,05 | ~0,33% | Alta |

> Spreads típicos CEX/DEX ficam entre 0,1% e 0,8%.
>
> O `tradeSizeFactor` do perfil é ignorado para pares que usam `trade-size-usd`.

**Calibração segura:**
- Não reduza `min-net-profit-usd` abaixo de $0,05 — custo de gás por tx é ~$0,05.
- `slippage-bps` entre 50–150: abaixo de 50 causa reverts em mercados movimentados.
- `trade-size-factor` alto (> 70%) maximiza lucro absoluto mas aumenta price impact.

---

## 9. Loop de arbitragem

### Par ETH/USDC (EthArbEngine)

```
[Evento Swap DEX ou 500 ms]
      │
      ▼
  ETH balance (on-chain, RPC)
  CEX price   (WebSocket, em memória)
  DEX price   (cache de eventos — zero eth_call)
      │
      ▼
  TradeDirection.from(cexPrice, dexPrice)
  spread = |CEX - DEX| / CEX
      │
      ▼
  Pré-filtros:
    ├─ saldo DEX suficiente?
    ├─ spread > dynamicFloor?
    └─ netProfit > minNetProfitUsd?
      │
      ▼
  Verificação de saldo CEX (snapshot em cache)
  Verificação de saldo DEX (checkTradeBalance)
      │
      ▼
  Guard: DEX price fresco — cancela se spread expirou/inverteu
      │
      ▼
  HedgedExecutionService.executeHedgedTrade()
    ├── DEX leg (background)  →  eth_call → sendRaw → polling receipt (15× 2s)
    └── CEX leg (síncrono)    →  IOC a mercado → polling fill (5× 200ms)
      │
      ▼
  Resultado:
    DEX falhou + CEX ok  → reverte posição CEX
    DEX ok + CEX vazia   → alerta SPLIT_FILL (Telegram)
    Ambas ok             → log lucro travado + refresh saldos
      │
      ▼
  Cooldown (padrão 3 s) · Kill-switch: K reverts → pause N min
```

### Pares altcoin (ArbEngine)

Mesmo fluxo, com diferenças:
- **Preço DEX via WebSocket** — `dexFeed.latestPriceFor(pair)` lê do cache de eventos; se `null` (pool sem swap recente), fallback para `execution.fetchDexPrice(pair)` via RPC
- Tick a cada `tick-interval-ms` (padrão 2000 ms) via `ScheduledExecutorService`
- `reserveUsdc()` atômico antes de DEX_BUY — evita race-condition entre pares
- `releaseUsdc()` no bloco `finally` — garante liberação em qualquer cenário

---

## 10. Stack técnica

| Componente | Tecnologia |
|---|---|
| Linguagem | Kotlin 2.1.20 |
| Framework | Spring Boot 3.4.3 |
| Build | Gradle 9.3.1 (Kotlin DSL, multi-módulo) |
| JVM | Java 21 |
| Blockchain | Web3j 4.10.3 |
| CEX feed | Coinbase WebSocket `wss://ws-feed.exchange.coinbase.com` |
| CEX trading | Coinbase Advanced Trade API v3 (JWT ES256, CDP key) |
| DEX | Uniswap V4 PoolManager — Base mainnet (chain ID 8453) |
| Preço DEX (hot-path) | Cache de eventos `eth_subscribe` Swap — zero eth_call (ETH **e** altcoins) |
| Preço DEX (guard) | `StateView.getSlot0(poolId)` → decodifica `sqrtPriceX96` |
| Smart contract | `ArbitrageRouterV2.sol` (custom) |
| Notificações | Telegram Bot API (async, fail-safe) |
| HTTP | OkHttp 4.12.0 |
| Serialização | Jackson (jackson-module-kotlin) |

---

## 11. Glossário

### Arbitragem e spread

**Spread** — Diferença percentual de preço entre CEX e DEX:
```
spread = |preçoCEX - preçoDEX| / preçoCEX
```

**Arbitragem CEX/DEX** — Explorar a diferença de preço comprando no mercado mais barato e vendendo no mais caro simultaneamente, sem exposição direcional.

**Delta-neutro** — Portfolio que não acumula risco direcional: cada compra tem uma venda correspondente no outro mercado.

**Dynamic Floor** — Spread mínimo calculado por ciclo que garante lucro real após todos os custos:
```
dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

**Split fill** — Situação de risco: perna DEX confirmada mas perna CEX não preenchida. O portfolio fica com exposição direcional até resolução manual.

**trade-size-usd** — Tamanho fixo em USD por trade por par, configurável individualmente no YAML. Alternativa ao `tradeSizeFactor` percentual do perfil global.

---

### Blockchain e rede

**Base mainnet** — L2 da Coinbase sobre o protocolo Optimism. Chain ID 8453. Gás ~10–100× mais barato que Ethereum mainnet.

**EOA** — *Externally Owned Account*. Carteira controlada por chave privada (a carteira on-chain do bot).

**eth_call** — Simulação de transação sem custo de gás. Usada para validar o swap antes de enviá-lo.

**sqrtPriceX96** — Preço interno do Uniswap V4 armazenado como `√preço × 2^96`.

**Pool fee** — Taxa paga aos provedores de liquidez a cada swap. Exemplos: 500 = 0,05% · 3000 = 0,3% · 10000 = 1,0%.

**Allowance** — Permissão ERC-20 concedida ao Router para gastar tokens. Aprovada como MAX_UINT256 no startup.

**Revert** — Falha de execução on-chain. Estado revertido ao ponto anterior; gás consumido é cobrado.

**SharedUsdcReserve** — Pool de USDC compartilhado entre todos os engines de altcoin. Operações `reserve()` / `release()` são atômicas via CAS — evita que dois pares gastem o mesmo USDC simultaneamente.

---

### Segurança

**Kill-switch** — Após K reverts consecutivos, o bot entra em cooldown de N minutos. Evita consumo de gás em falhas em série.

**GAS_RESERVE_ETH** — Piso absoluto de ETH na carteira on-chain (0,010 ETH). DEX_SELL bloqueado se o saldo pós-trade ficaria abaixo disso.

**Guard de spread fresco** — Antes de assinar a transação, o bot busca um preço DEX novo. Se o spread expirou ou inverteu, o trade é cancelado sem custo.

**Stale guard (preço CEX)** — Se o WebSocket da Coinbase ficar silencioso por mais de 30 s, o preço é considerado desatualizado e os ciclos são pausados automaticamente até a reconexão.

**Validação de pool no startup** — O `PairEngineConfig` consulta a `StateView` on-chain antes de iniciar qualquer engine de altcoin. Se a pool não existir ou o `pool-fee` divergir, o startup falha com mensagem de correção (fail-fast).

**Erro 401 na Coinbase (WSL2)** — O WSL2 pode perder sincronia de relógio após o Windows hibernar. Como a autenticação JWT usa timestamp, um drift > 120 s causa HTTP 401. Corrija com:
```bash
sudo hwclock --hctosys
```

---

### Journal e recuperação

**HedgeJournal** — Arquivo JSON local que persiste o estado da perna CEX "em voo". Garante que, em caso de crash, o bot consiga detectar e reverter posições abertas no startup seguinte.

**clientOrderId** — UUID gerado localmente pelo bot antes de chamar `placeMarketOrder`. É enviado à Coinbase como identificador idempotente da ordem. Em caso de crash, permite consultar retroativamente se a ordem foi preenchida, mesmo sem persistência local do fill.

**Entrada pendente** — `JournalEntry` gravada com `filled=false` imediatamente antes de enviar a ordem à Coinbase. Representa o estado "intenção de trade" — ainda não há confirmação de fill.

**Entrada confirmada** — `JournalEntry` com `filled=true`, `cexOrderId` e `filledSize` preenchidos. Gravada após `placeMarketOrder` retornar com sucesso. Representa uma posição CEX aberta que precisa ser coberta pela perna DEX.

**Reconciliação de órfão** — Processo executado no startup do `HedgedExecutionService` que lê o journal, identifica o estado (`filled=false` ou `filled=true`) e toma a ação correta: consultar a Coinbase pelo `clientOrderId`, reverter a posição se necessário, e limpar o journal.

**Janela de corrida (journal)** — Intervalo de tempo entre o fill de uma ordem na Coinbase e a gravação desse fill no disco. Se o processo morrer nessa janela, a posição fica órfã. A entrada pendente (`filled=false`) fecha essa janela ao registrar a intenção antes da chamada HTTP.

---

### Auto-rebalance CEX

**Auto-rebalance CEX** — Rotina agendada (`RebalanceService`) que detecta quando a alocação do portfólio Coinbase de um par se afasta do alvo e executa uma ordem de mercado para corrigi-la. Opera exclusivamente na CEX — sem perna DEX, sem custo de gás.

**`rebalance-target-base-pct`** — Fração-alvo do portfólio CEX alocada no token base (ex: `0.50` = 50%). Quando ausente, o par é ignorado pelo scheduler.

**`rebalance-threshold-pct`** — Desvio mínimo (em pontos percentuais) para disparar o rebalance. `0.15` = ação apenas se a alocação real estiver a mais de 15 pp do alvo.

**Mid-price** — Preço médio calculado como `(melhor bid + melhor ask) / 2`, obtido via endpoint REST `/best_bid_ask` da Coinbase. Usado pelo rebalance para estimar o valor em USDC do token base sem executar nenhuma ordem de teste.

**Drift de portfólio** — Acúmulo progressivo de desvio de alocação causado por assimetrias nos fills das duas pernas do hedge (slippage, arredondamento, fills parciais). O auto-rebalance corrige esse drift periodicamente antes que inviabilize novos trades.

---

### Impacto de preço e liquidez

**Liquidez ativa (`L`)** — `uint128` retornado por `StateView.getLiquidity(poolId)` da Uniswap V4. Representa a liquidez concentrada no tick corrente, equivalente ao produto `√(x·y)` das reservas virtuais. Quanto menor o `L`, maior o impacto de qualquer trade.

**Reservas virtuais** — Representação equivalente à AMM V2 para o tick ativo de uma pool V3/V4:
```
vReserve0 = L / √priceRaw
vReserve1 = L × √priceRaw
impact    = amountIn_raw / vReserve_do_token_gasto
```

**`price-impact-est-pct`** — Fallback conservador de impacto de preço configurado por par no YAML. Usado quando a consulta RPC de liquidez falha. O valor padrão (0,05%) é adequado para pools profundas; pools rasas exigem valores maiores (ex: AERO = 0,35%).

**`checkTakerFee()`** — Verificação de startup do `StartupHealthCheck` que consulta a taxa real de taker via `/transaction_summary` da Coinbase e compara com o valor configurado em `coinbase.taker-fee-pct`. Taxa incorreta causa underestimation do custo CEX e pode fazer o bot executar trades que parecem lucrativos mas não são.
