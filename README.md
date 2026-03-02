# arb-engine — Motor de Arbitragem CEX/DEX Multi-Module

Motor de arbitragem de alta performance **CEX/DEX** escrito em **Kotlin + Spring Boot 3 + Gradle (Kotlin DSL)**, operando sobre a **Uniswap V4 na Base mainnet**. Compara continuamente o preço spot do Coinbase (CEX) com o preço da pool ETH/USDC no PoolManager V4 (DEX) e executa trades de arbitragem, além de possuir funções ativas de gerenciamento de inventário e observabilidade.

---

## Sumário

1. [Visão Geral da Arquitetura](#1-visão-geral-da-arquitetura)
2. [Estrutura de Módulos](#2-estrutura-de-módulos)
3. [Grafo de Dependências](#3-grafo-de-dependências)
4. [Componentes Detalhados](#4-componentes-detalhados)
5. [Guia de Configuração e Inicialização](#5-guia-de-configuração-e-inicialização)
6. [Perfis de Estratégia e Calibração de Limites](#6-perfis-de-estratégia-e-calibração-de-limites)
7. [Lógica de Rebalanceamento Inicial (Startup)](#7-lógica-de-rebalanceamento-inicial-startup)
8. [Loop de Arbitragem (EthArbEngine)](#8-loop-de-arbitragem-etharbenginef)
9. [Stack Técnica](#9-stack-técnica)
10. [Glossário](#10-glossário)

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
- `MIN_GAS_RESERVE` = 0.01 ETH (piso absoluto imutável — SELL bloqueado abaixo disso)
- Gas de envio: `GAS_LIMIT` = 2.000.000 (com reembolso do não-utilizado pela rede)

---

#### `InventoryService` (@Service)
Monitoramento de portfólio e cálculo de spread dinâmico.

| Método / Constante | Descrição |
|---|---|
| `refreshBalances()` | Leitura atômica ETH + USDC com cache via AtomicReference |
| `snapshot()` | Cria `InventorySnapshot` imutável para captura pré-trade |
| `calculateDynamicMinSpread()` | Floor dinâmico: `(gasCost + poolFee + minNetProfit) / tradeSize` |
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

**Constantes críticas** (ver tabela completa na [seção 6](#6-perfis-de-estratégia-e-calibração-de-limites)):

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

## 6. Perfis de Estratégia e Calibração de Limites

### Como o piso dinâmico é calculado

O bot só executa um trade quando o spread supera o **Dynamic Floor**:

```
dynamicFloor = (gasCostUsd + poolFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

| Variável | Valor de referência | Fonte |
|---|---|---|
| `gasCostUsd` | ~$0.05 | 200k gas × 0.1 gwei × preço ETH |
| `poolFeeUsd` | 0.3% × tradeSizeUsd | Pool ETH/USDC fee tier 3000 |
| `minNetProfitUsd` | configurável por perfil | `application.yml` |
| `tradeSizeUsd` | `saldoDisponível × tradeSizeFactor` | configurável por perfil |

Além do `dynamicFloor`, o filtro de `netProfitUsd > 0` impõe que `spread > SLIPPAGE_ESTIMATE_PCT (0.30%)`. Nos três perfis o `dynamicFloor` é sempre maior do que esse valor, então é sempre o limite dominante.

### Tabela de referência por perfil

Calculado com: ETH = $2.500, carteira com $500 USDC disponíveis.

| Perfil | Tamanho/trade | Min. lucro | Pool fee/trade | Gas/trade | **Spread mínimo** | Frequência esperada |
|---|---|---|---|---|---|---|
| `CONSERVATIVE` | $50 (10%) | $0.15 | $0.15 | $0.05 | **~0.70%** | Baixa — apenas em volatilidade alta |
| `MODERATE` | $150 (30%) | $0.10 | $0.45 | $0.05 | **~0.47%** | Média |
| `AGGRESSIVE` | $400 (80%) | $0.05 | $1.20 | $0.05 | **~0.33%** | Alta |

> Spreads típicos de ETH/USDC (CEX vs DEX) ficam entre **0.1% e 0.8%**. Oportunidades acima de 0.5% são comuns em períodos de volatilidade moderada.

### Regras de calibração segura

**`trade-size-factor`** — Percentual do saldo por trade:
- Valores altos (> 70%) maximizam lucro absoluto mas aumentam price impact e risco de slippage
- Valores baixos (< 15%) reduzem o lucro absoluto, tornando difícil cobrir o custo fixo de gas

**`min-net-profit-usd`** — Lucro mínimo exigido acima dos custos:
- Não reduza abaixo de `$0.05` — o custo de gas por tx no Base é ~$0.05, e o `dynamicFloor` já inclui esse valor
- Aumentar esse valor eleva o `dynamicFloor` e reduz a frequência de trades

**`slippage-bps`** — Tolerância de movimento de preço durante execução (sqrtPriceLimit):
- Muito baixo (< 50 bps): mais reverts em momentos de volatilidade
- Muito alto (> 200 bps): risco de execução a preço significativamente pior que o estimado
- Faixa segura: 50–150 bps dependendo do perfil de risco

### Constantes fixas no código (EthArbEngine)

Estas constantes não estão no `application.yml`. Alterar exige recompilação.

| Constante | Valor | Descrição |
|---|---|---|
| `GAS_PRICE` | 0.1 gwei | Preço de gas enviado às transações |
| `GAS_LIMIT` (estimativa) | 200.000 | Usado apenas para calcular `gasCostUsd` no floor |
| `GAS_RESERVE_CRITICAL` | 0.010 ETH | Abaixo disso: modo Refuel (BUY com critérios relaxados) |
| `SLIPPAGE_ESTIMATE_PCT` | 0.30% | Custo de execução estimado para filtro de P&L |
| `COOLDOWN_MS` | 10.000 ms | Intervalo mínimo entre dois trades |
| `MIN_USDC_TO_BUY` | $10.00 | Saldo mínimo de USDC para abrir um BUY |

---

## 7. Lógica de Rebalanceamento Inicial (Startup)

Antes de engatilhar o loop de 500ms, o motor executa uma rotina de startup:

1. **Auto-Approve / Resgate:** `WalletManager.ensureStartupApprovals()` garante allowance MAX_UINT256 no V4 PoolManager, com polling de confirmação. Em seguida, `rescueRouterFunds()` resgata poeira (dust) presa no RouterV2.

2. **Avaliação de Inventário:** `InventoryService.checkAndCalculateStartupRebalance()` cruza valores CEX com saldo local. Se o patrimônio desviar da meta além do threshold, programa um swap de utilidade.

3. **Execução Resiliente (Fallback de Liquidez):**
   - Swap de utilidade pela pool mais profunda (fee 3000 — 0.3%), tolerando slippage forçado de 5% (500 bps).
   - Se o pacote exceder a liquidez disponível nos ticks, a simulação (eth_call) reverte silenciosamente e o bot ativa modo de contingência: corta a ordem pela metade e tenta novamente.

4. **Ignição:** Somente após resolver todas as pendências, `startupComplete = true` libera o loop principal.

---

## 8. Loop de Arbitragem (EthArbEngine)

```
[500ms tick]
      │
      ▼
  Refuel check ──► ETH < 0.010 ETH? ──► Modo Refuel (critérios BUY relaxados)
      │
      ▼
  Fetch CEX price (CoinbasePriceFeed — AtomicReference, zero RPC)
  Fetch DEX price (ExecutionService → StateView.getSlot0)
      │
      ▼
  Spread = |CEX - DEX| / CEX
  Side  = BUY (CEX > DEX) | SELL (DEX > CEX)
      │
      ▼
  Pré-filtros:
    - Saldo suficiente? (ETH para SELL, USDC ≥ $10 para BUY)
    - spread > dynamicFloor? (cobre gas + pool fee + min lucro)
    - netProfit > 0? (spread > SLIPPAGE_ESTIMATE_PCT 0.30%)
    - lucro bruto > gas + pool fees? (margem positiva)
    - buy-enabled? (ou modo Refuel tem prioridade)
      │
      ▼
  ExecutionService.executeTrade()
    ├── eth_call (simulação — rejeita sem custo de gas)
    ├── sendRawTransaction (dispatch)
    └── polling receipt (15× 2s = até 30s)
      │
      ▼
  TelegramService.sendTradeNotification() [async]
  DashboardTUI.render()
  Kill-switch: 5 reverts consecutivos → cooldown de 5 min
  Cooldown pós-trade: 10s antes do próximo ciclo executável
```

**Constantes de segurança (imutáveis via código):**

| Constante | Valor | Descrição |
|---|---|---|
| `GAS_RESERVE_CRITICAL` | 0.010 ETH | Limiar do modo Refuel |
| `MIN_GAS_RESERVE` | 0.010 ETH | SELL bloqueado se pós-trade ficaria abaixo disso |
| `MIN_USDC_TO_BUY` | $10.00 | Mínimo USDC para executar BUY |
| `SLIPPAGE_ESTIMATE_PCT` | 0.30% | Estimativa de custo de execução para filtro P&L |
| `COOLDOWN_MS` | 10.000 ms | Janela de espera após cada trade |
| Kill-switch trigger | 5 reverts | Ativa cooldown global de 5 minutos |

---

## 9. Stack Técnica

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

---

## 10. Glossário

Termos técnicos usados no código, nos logs e nesta documentação.

---

### Blockchain e Rede

**CEX** — *Centralized Exchange*. Corretora centralizada. Neste projeto: Coinbase. Fornece o preço de referência via WebSocket.

**DEX** — *Decentralized Exchange*. Corretora descentralizada on-chain. Neste projeto: Uniswap V4 na Base mainnet. O preço é determinado pela liquidez da pool.

**Base mainnet** — Blockchain L2 (Layer 2) da Coinbase, construída sobre o protocolo Optimism. Transações mais rápidas e baratas que a Ethereum mainnet. Chain ID: 8453.

**EOA** — *Externally Owned Account*. Carteira controlada por chave privada (a carteira do bot). Distinto de contratos inteligentes.

**wei / gwei / ETH** — Denominações do Ether. `1 ETH = 1e9 gwei = 1e18 wei`. Gas é medido em gwei; saldos são armazenados em wei.

**RPC** — *Remote Procedure Call*. Chamada à API do nó blockchain (ex.: Alchemy, Infura) para ler saldos, enviar transações ou simular chamadas.

**eth_call** — Chamada de leitura (read-only) ao nó que simula a execução de uma transação sem custo de gas. Usada para validar swaps antes de enviá-los.

**Receipt (recibo de transação)** — Confirmação on-chain de que uma transação foi incluída em um bloco. Contém status (sucesso ou revert), gas consumido e logs de eventos.

**Revert** — Falha de execução de uma transação on-chain. O estado é revertido ao ponto anterior e o gas consumido até o revert é cobrado.

---

### Custos de Transação

**Gas** — Unidade que mede o esforço computacional de uma operação on-chain. Cada instrução EVM tem um custo fixo em gas. No Base L2, um swap Uniswap V4 consome aproximadamente 150k–200k gas.

**Gas Price** — Preço pago por unidade de gas, em gwei. Define a prioridade e o custo total da transação: `custo = gasUsado × gasPrice`. Neste bot: 0.1 gwei.

**Gas Limit** — Quantidade máxima de gas que o bot autoriza para uma transação. Se a execução ultrapassar esse limite, a transação reverte. O gas não utilizado é reembolsado.

**Gas Reserve** — Saldo mínimo de ETH mantido na carteira para cobrir transações futuras. Se cair abaixo de `MIN_GAS_RESERVE` (0.010 ETH), operações de SELL são bloqueadas.

**Pool Fee** — Taxa paga aos provedores de liquidez (LPs) a cada swap. Na pool ETH/USDC deste projeto: **0.3%** do volume negociado (fee tier 3000). É o principal custo de cada trade.

---

### Preços e Arbitragem

**Spread** — Diferença percentual entre o preço CEX e o preço DEX:
```
spread = |preçoCEX - preçoDEX| / preçoCEX
```
O spread representa a oportunidade de arbitragem. O bot opera quando `spread > dynamicFloor`.

**Arbitragem** — Estratégia de lucro que explora diferenças de preço do mesmo ativo em mercados distintos. Aqui: comprar ETH barato no DEX quando CEX > DEX, ou vender ETH caro no DEX quando DEX > CEX.

**BUY** — O bot compra ETH com USDC na DEX. Executado quando `preçoCEX > preçoDEX` (ETH está mais barato na DEX que no mercado global).

**SELL** — O bot vende ETH por USDC na DEX. Executado quando `preçoDEX > preçoCEX` (ETH está mais caro na DEX que no mercado global).

**Slippage** — Diferença entre o preço esperado no momento da decisão e o preço efetivo de execução on-chain. Causado por movimentação de preço entre o envio e a confirmação da transação, ou por price impact. Controlado via `sqrtPriceLimitX96`.

**Price Impact** — Efeito que o próprio trade causa no preço da pool. Trades maiores movem mais o preço, aumentando o custo efetivo. Reduzido com tamanhos menores de trade.

**sqrtPriceX96** — Representação interna do preço em pools Uniswap V4. O preço é armazenado como `√preço × 2^96` para evitar números fracionários no EVM. O bot decodifica esse valor para obter o preço DEX legível.

---

### Filtros e Lógica do Bot

**Dynamic Floor** — Spread mínimo calculado dinamicamente a cada ciclo de 500ms:
```
dynamicFloor = (gasCostUsd + poolFeeUsd + minNetProfitUsd) / tradeSizeUsd
```
Garante que o bot só opere quando o lucro esperado cobre todos os custos mais o mínimo configurado.

**Inventory Bias** — Ajuste no piso de spread baseado na composição do portfólio. Se ETH representa > 70% do patrimônio, o bot eleva o critério para SELLs, incentivando reequilíbrio natural via BUYs.

**Refuel Mode** — Modo de emergência ativado quando `saldoETH < GAS_RESERVE_CRITICAL (0.010 ETH)`. BUYs passam com critérios relaxados para recompor o ETH necessário para pagar gas. SELLs são bloqueados (evitam reduzir ainda mais o ETH).

**Kill-switch** — Circuito de proteção automático. Após 5 reverts consecutivos, o bot entra em cooldown de 5 minutos para evitar consumo de gas em sequência de falhas.

**Cooldown** — Intervalo mínimo de espera entre dois trades consecutivos (10 segundos). Evita execuções em rajada sobre o mesmo movimento de preço.

**Net Profit** — Lucro estimado após descontar o custo de slippage: `netProfitUsd = profitUsd - slippageCostUsd`. O trade só prossegue se for positivo.

---

### Uniswap V4

**Pool** — Par de tokens com liquidez provida por LPs. Identificada por uma `PoolKey`: token0, token1, fee tier, tick spacing e endereço de hooks.

**Tick / Tick Spacing** — O preço de uma pool V4 é discretizado em "ticks". O `tickSpacing` define a granularidade: pools com fee 0.3% usam tickSpacing 60. Preços só podem existir em múltiplos do tick spacing.

**PoolManager** — Contrato central do Uniswap V4 que gerencia todas as pools. Endereço na Base: `0x000000000022D473030F116dDEE9F6B43aC78BA3`.

**StateView** — Contrato auxiliar de leitura do Uniswap V4. Expõe `getSlot0(poolId)` que retorna o `sqrtPriceX96` atual, usado pelo bot para calcular o preço DEX sem custo de gas.

**Allowance** — Permissão concedida a um contrato para gastar tokens ERC-20 em nome da carteira. O bot aprova `MAX_UINT256` (permissão ilimitada) para o Router no startup, evitando aprovações a cada trade.
