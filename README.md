# arb-engine — Motor de Arbitragem CEX/DEX Multi-Module

Motor de arbitragem de alta performance **CEX/DEX** escrito em **Kotlin + Spring Boot 3 + Gradle (Kotlin DSL)**, operando sobre a **Uniswap V4 na Base mainnet**. Compara continuamente o preço spot do Coinbase (CEX) com o preço da pool ETH/USDC no PoolManager V4 (DEX) e executa trades de arbitragem, além de possuir funções ativas de gerenciamento de inventário e observabilidade.

---

## Sumário

1. [Visão Geral da Arquitetura](#1-visão-geral-da-arquitetura)
2. [Estrutura de Módulos](#2-estrutura-de-módulos)
3. [Grafo de Dependências](#3-grafo-de-dependências)
4. [Componentes Detalhados](#4-componentes-detalhados)
5. [Guia de Configuração e Inicialização](#5-guia-de-configuração-e-inicialização)
6. [Lógica de Rebalanceamento Inicial (Startup)](#6-lógica-de-rebalanceamento-inicial-startup)
7. [Loop de Arbitragem (EthArbEngine)](#7-loop-de-arbitragem-etharbenginef)
8. [Stack Técnica](#8-stack-técnica)

---

## 1. Visão Geral da Arquitetura

O sistema é organizado em **6 módulos Gradle** com isolamento estrito de responsabilidades:

- **`arb-domain`** — Modelos de domínio puros, sem dependências de framework
- **`arb-core`** — Infraestrutura Web3, serviços de execução, inventário e observabilidade
- **`arb-monitor`** — Feeds de preço e radar passivo de mercado (WebSocket Coinbase, WatchlistMonitor)
- **`arb-engine-eth`** — Loop de arbitragem ETH/USDC (500ms tick)
- **`arb-engine-alt`** — Motor secundário para altcoins (2s tick, stub)
- **`arb-app`** — Entrypoint Spring Boot

A separação previne falhas em cascata: se o WebSocket da Coinbase travar o thread do `arb-monitor`, o agendador do `arb-engine-eth` continua vivo via referências atômicas em memória.

---

## 2. Estrutura de Módulos

| Módulo | Descrição | Componentes Principais |
|---|---|---|
| `:arb-domain` | Modelos de domínio puros. Sem Spring, sem Web3j — só Kotlin. | `TradeEvent`, `TradeMetrics`, `TradeContext`, `TradeError` |
| `:arb-core` | Infraestrutura técnica: Web3, execução, inventário, métricas, dashboard. | `WalletManager`, `ExecutionService`, `InventoryService`, `TransactionFactory`, `ArbitrageMetrics`, `DashboardTUI`, `TelegramService`, `ArbitrageProfileConfig` |
| `:arb-monitor` | Camada de observabilidade e feeds de mercado, isolada das estratégias. | `CoinbasePriceFeed` (WebSocket), `WatchlistMonitor`, `DiagnosticHeartbeat` |
| `:arb-engine-eth` | Motor principal de alta frequência para o par `ETH/USDC` (tick: 500ms). | `EthArbEngine` |
| `:arb-engine-alt` | Motor secundário (Sniper) para tokens alternativos (tick: 2s). | `AltArbEngine` |
| `:arb-app` | Entrypoint do Spring Boot. Orquestra dependências e recursos. | `ArbitrageApplication` |

---

## 3. Grafo de Dependências

```
arb-domain
    └── arb-core  (depende de arb-domain)
            └── arb-monitor  (depende de arb-core)
                    ├── arb-engine-eth  (depende de arb-domain + arb-core + arb-monitor)
                    └── arb-engine-alt  (depende de arb-domain + arb-core + arb-monitor)
                                └── arb-app  (depende de arb-core + arb-monitor + arb-engine-eth + arb-engine-alt)
```

> `arb-domain` não possui dependências de runtime. É o único módulo framework-agnostic.

---

## 4. Componentes Detalhados

### 4.1 arb-domain — Telemetria de Trades

| Classe | Responsabilidade |
|---|---|
| `TradeEvent` | Ciclo de vida completo de um trade: tipo, estágio (SIMULATION/EXECUTION/DISPATCH), par, lado (BUY/SELL), tamanho em ETH, métricas, contexto e erro. |
| `TradeMetrics` | Lucro bruto, custo de gas e lucro líquido em USD, tx hash e latência (ms). |
| `TradeContext` | Snapshot pré-trade: endereço, balanços ETH/USDC, dados da pool DEX (sqrtPrice, fee, tickSpacing), allowances. |
| `TradeError` | Motivo de revert, raw data e gas consumido no revert. |

---

### 4.2 arb-core — Infraestrutura

#### `WalletManager` (@Service)
Gerenciamento centralizado de carteira e saúde de fundos.

| Método | Descrição |
|---|---|
| `getEthBalanceRaw()` | Saldo ETH nativo (wei) via RPC |
| `getErc20BalanceRaw()` | Saldo ERC-20 via eth_call |
| `getTokenAllowance()` | Consulta allowance de um spender |
| `ensureApprovals()` | Aprova MAX_UINT256 para tokens da watchlist (fire-and-forget) |
| `ensureStartupApprovals()` | Idem, com polling de confirmação on-chain (até 30s) |
| `rescueRouterFunds()` | Recuperação de USDC/ETH presos no RouterV2 |
| `emergencyWithdraw()` | Recuperação completa de fundos |

Tokens monitorados: `USDC`, `cbETH`, `AERO`, `DEGEN`, `VIRTUAL`.

---

#### `ExecutionService` (@Service)
Execução on-chain de trades e resiliência de RPC.

| Método | Descrição |
|---|---|
| `withRetry()` | Wrapper de resiliência: 3 tentativas com backoff de 200ms |
| `fetchDexPrice()` | Preço DEX via `StateView.getSlot0()` (decodifica `sqrtPriceX96`) |
| `executeTrade()` | Fluxo completo: simulação via eth_call → dispatch → polling de receipt (15× 2s) |
| `checkTradeBalance()` | Validação pré-trade: saldo, allowance e reserva de gas |
| `initializeStartupRoutine()` | Sequência de dois passos: approvals + resgate de fundos |

**Constantes de segurança:**
- `MIN_GAS_RESERVE` = 0.01 ETH (piso absoluto)
- Slippage interno: 1% (100 bps)

---

#### `InventoryService` (@Service)
Monitoramento de portfólio e cálculo de spread dinâmico.

| Método / Constante | Descrição |
|---|---|
| `refreshBalances()` | Leitura atômica ETH + USDC com cache via AtomicReference |
| `snapshot()` | Cria `InventorySnapshot` imutável para captura pré-trade |
| `calculateDynamicMinSpread()` | Floor dinâmico garantindo lucro mínimo `MIN_NET_PROFIT_USD` ($0.20) |
| `checkAndCalculateStartupRebalance()` | Rebalanceamento inicial com cooldown de 10 min |
| `updatePortfolioMetrics()` | @Scheduled(60s) — Rastreia % ETH para bias de inventário |
| `MIN_SPREAD_PCT` | 0.15% (piso de spread) |
| `BIAS_ETH_THRESHOLD` | 70% — Acima disso, bias de SELL ativado |
| `BIAS_SELL_SPREAD` | 0.25% — Spread adicional quando portfólio é ETH-heavy |

---

#### `TransactionFactory` (@Component)
Encoding ABI para chamadas Uniswap V4.

| Método | Descrição |
|---|---|
| `encodeSwapArgs()` | Calldata completo para `executeArbi((PoolKey),(SwapParams))` |
| `computePoolId()` | `keccak256(PoolKey)` para consultas de estado |
| `decodeRevertReason()` | Decodifica `Error(string)` / `Panic(uint256)` |
| `isRevertData()` | Detecta reverts ABI-encoded |

Aplica `TickMath` boundaries no `sqrtPrice` para evitar reverts por tick inválido.

---

#### `ArbitrageProfileConfig` (@Configuration)
Perfis de estratégia parametrizáveis (`AGGRESSIVE`, etc.).

Cada perfil define: tamanho de trade (% do portfólio), lucro mínimo, slippage bps e outros ajustes finos de estratégia.

---

#### `ArbitrageMetrics` (@Component)
Métricas thread-safe via `AtomicLong`/`AtomicReference`.

- `totalTrades` — Contador de trades
- `buySkipsUsdc` — BUYs pulados por saldo insuficiente
- `initialTotalEth` — Capital inicial (set idempotente no startup)
- `avgLatencyMs()` — Latência média de decisão de trade

---

#### `DashboardTUI` (@Component)
Interface terminal (ANSI escape codes) com refresh contínuo.

Exibe: oportunidades detectadas, latência média, patrimônio inicial e atual, delta líquido (Δ ETH e %), status do gas tank (OK/LOW/CRIT com barra de progresso), status de rebalanceamento e estatísticas de USDC skips.

Thresholds de gas: `FULL` = 0.1 ETH · `LOW` = 0.02 ETH · `CRITICAL` = 0.005 ETH.

---

#### `TelegramService` (@Service)
Notificações assíncronas (@Async) de eventos de trade via Telegram Bot API.

Envia: lado do trade (BUY/SELL), amount, P&L (Δ ETH, total ETH) e link para o Basescan. Falha graciosamente se credenciais não estiverem configuradas.

---

### 4.3 arb-monitor — Feeds de Mercado

#### `CoinbasePriceFeed` (@Service, implements PriceFeed)
WebSocket para `wss://ws-feed.exchange.coinbase.com`.

- Subscreve: `ETH-USD`, `UNI-USD`, `LINK-USD`, `ENA-USD`
- Armazena preços em `ConcurrentHashMap` com `AtomicReference`
- Auto-reconecta em caso de falha

#### `WatchlistMonitor` (@Service)
Radar passivo de altcoins — 100% independente do loop de arbitragem.

Pares monitorados: `cbETH`, `AERO`, `DEGEN`, `VIRTUAL`. A cada 10s, loga spread CEX/DEX para cada token tentando fee tiers 100, 500 e 3000 bps.

#### `DiagnosticHeartbeat` (@Service)
Logger de observabilidade pura. A cada 10s loga o spread CEX vs DEX do par principal. Sem lógica de trade.

---

### 4.4 arb-engine-eth — Loop Principal

#### `EthArbEngine` (@Service)
Orquestrador central do loop de arbitragem ETH/USDC (tick: 500ms).

**Startup** (`@EventListener ApplicationReadyEvent`)
1. Captura balanço inicial para delta tracking
2. Garante approvals via `ExecutionService`
3. Executa rebalanceamento de startup (com cooldown)
4. Inicializa perfil de estratégia

**Loop `evaluate()` @Scheduled(500ms)**

| Passo | Descrição |
|---|---|
| 1 | Verifica saldo ETH + detecta modo Refuel (< 0.002 ETH) |
| 2 | Busca preços CEX + DEX com retry |
| 3 | Calcula spread: `|CEX - DEX| / CEX` |
| 4 | Determina lado: BUY se CEX > DEX, SELL caso contrário |
| 5 | Pré-filtro: verifica saldo suficiente |
| 6 | Captura snapshot pré-trade para delta pós-trade |
| 7 | Estima custo: gas + pool fees + slippage |
| 8 | Aplica floor dinâmico + bias de inventário |
| 9 | Filtra se spread ≤ mínimo efetivo |
| 10 | Rejeita se `netProfit` ≤ 0 |
| 11 | Proteção de margem: pula se lucro < gas + pool fees |
| 12 | Override do modo Refuel (critérios relaxados para BUY quando gas crítico) |
| 13 | Filtro de estratégia buy-enabled (com exceção para Refuel) |
| 14 | Executa trade com snapshot pré-trade |
| 15 | **Kill-switch:** cooldown após 5+ reverts consecutivos |

**Constantes críticas:**

| Constante | Valor | Descrição |
|---|---|---|
| `GAS_RESERVE_CRITICAL` | 0.002 ETH | Limiar do modo Refuel |
| `MIN_USDC_TO_BUY` | $10.00 | Mínimo USDC para executar BUY |
| `SLIPPAGE_ESTIMATE_PCT` | 1.00% | Estimativa de slippage (100 bps) |
| Cooldown pós-trade | 30s | Janela de espera após execução |
| Kill-switch trigger | 5 reverts | Ativa cooldown de segurança |

---

### 4.5 arb-engine-alt — Motor de Altcoins (Stub)

`AltArbEngine` (@Service) — Agendado a cada 2s. Stub para implementação futura da estratégia de altcoins usando dados do `WatchlistMonitor`.

---

## 5. Guia de Configuração e Inicialização

### Passo 1: Arquivo `.env`

Na raiz do projeto, crie o arquivo `.env` com as credenciais:

```env
BASE_RPC_URL="sua_url_alchemy_ou_infura"
WALLET_PK="sua_private_key_aqui"
TELEGRAM_BOT_TOKEN="token_opcional"
TELEGRAM_CHAT_ID="chat_id_opcional"
```

### Passo 2: Configuração da Estratégia (`application.yml`)

Localizado em `arb-app/src/main/resources/application.yml`:

```yaml
arbitrage:
  inventory:
    auto-rebalance-at-startup: true
    target-eth-pct: 0.30          # Meta: 30% ETH / 70% USDC
    rebalance-threshold-pct: 0.15 # Tolera até 15% de desvio
  strategy:
    buy-enabled: true
    profile: AGGRESSIVE           # Perfil de estratégia ativo
```

### Passo 3: Compilar e Executar

```bash
# Compilar todo o projeto
./gradlew clean build -x test

# Executar
./gradlew :arb-app:bootRun
```

**Requisitos:** Java 21+ · Kotlin 2.1.20+

---

## 6. Lógica de Rebalanceamento Inicial (Startup)

Antes de engatilhar o loop de 500ms, o motor executa uma rotina de startup:

1. **Auto-Approve / Resgate:** `WalletManager.ensureStartupApprovals()` garante allowance MAX_UINT256 no V4 PoolManager, com polling de confirmação. Em seguida, `rescueRouterFunds()` resgata poeira (dust) presa no RouterV2.

2. **Avaliação de Inventário:** `InventoryService.checkAndCalculateStartupRebalance()` cruza valores CEX com saldo local. Se o patrimônio desviar da meta além do threshold, programa um swap de utilidade.

3. **Execução Resiliente (Fallback de Liquidez):**
   - Swap de utilidade pela pool mais profunda (fee 3000 — 0.3%), tolerando slippage forçado de 5% (500 bps).
   - Se o pacote exceder a liquidez disponível nos ticks, a simulação (eth_call) reverte silenciosamente e o bot ativa modo de contingência: corta a ordem pela metade e tenta novamente.

4. **Ignição:** Somente após resolver todas as pendências, `startupComplete = true` libera o loop principal.

---

## 7. Loop de Arbitragem (EthArbEngine)

```
[500ms tick]
      │
      ▼
  Refuel check ──► gas < 0.002 ETH? ──► Modo Refuel (critérios BUY relaxados)
      │
      ▼
  Fetch CEX price (CoinbasePriceFeed)
  Fetch DEX price (ExecutionService → StateView.getSlot0)
      │
      ▼
  Spread = |CEX - DEX| / CEX
  Side  = BUY (CEX > DEX) | SELL (DEX > CEX)
      │
      ▼
  Pré-filtros:
    - Saldo suficiente?
    - spread > minSpread + inventoryBias?
    - netProfit > 0?
    - lucro > gas + pool fees?
    - buy-enabled? (ou modo Refuel?)
      │
      ▼
  ExecutionService.executeTrade()
    ├── eth_call (simulação)
    ├── sendRawTransaction (dispatch)
    └── polling receipt (15× 2s)
      │
      ▼
  TelegramService.sendTradeNotification() [async]
  DashboardTUI.render()
  Kill-switch check (5+ reverts → cooldown)
```

---

## 8. Stack Técnica

| Componente | Tecnologia |
|---|---|
| Linguagem | Kotlin 2.1.20 |
| Framework | Spring Boot 3.4.3 (Coroutines + Async Schedulers) |
| Build | Gradle 9.3.1 (Kotlin DSL, Multi-Module) |
| JVM | Java 21 |
| Blockchain | Web3j 4.10.3 |
| CEX Provider | Coinbase Exchange WebSocket (`wss://ws-feed.exchange.coinbase.com`) |
| DEX | Uniswap V4 (PoolManager nativo) — Base mainnet (chain ID 8453) |
| Smart Contract | `ArbitrageRouterV2.sol` (custom) |
| Preço DEX | `StateView.getSlot0(poolId)` → decodifica `sqrtPriceX96` |
| Notificações | Telegram Bot API (async, fail-safe) |
| HTTP Client | OkHttp 4.12.0 |
| Serialização | Jackson (jackson-module-kotlin) |
