# arb-engine — Motor de Arbitragem CEX/DEX

Motor de arbitragem **delta-neutro** escrito em **Kotlin + Spring Boot 3**, operando sobre **Uniswap V4 na Base mainnet**. Captura o spread entre o preço Coinbase (CEX) e a pool ETH/USDC no PoolManager V4 (DEX) executando ambas as pernas simultaneamente — sem acúmulo direcional de inventário.

---

## Sumário

1. [Como funciona](#1-como-funciona)
2. [Arquitetura de módulos](#2-arquitetura-de-módulos)
3. [Componentes](#3-componentes)
4. [Configuração](#4-configuração)
5. [Perfis de estratégia](#5-perfis-de-estratégia)
6. [Loop de arbitragem](#6-loop-de-arbitragem)
7. [Stack técnica](#7-stack-técnica)
8. [Glossário](#8-glossário)

---

## 1. Como funciona

O bot opera em modo **hedge dual-leg**: cada oportunidade detectada dispara duas ordens de forma simultânea, neutralizando a exposição direcional ao preço do ETH.

```
cexPrice > dexPrice  →  DEX_BUY  + CEX SELL
                         compra ETH no DEX   |   vende ETH na CEX
                         (DEX está barato)

dexPrice > cexPrice  →  DEX_SELL + CEX BUY
                         vende ETH no DEX    |   compra ETH na CEX
                         (DEX está caro)
```

O lucro é o spread travado entre os dois preços, menos pool fee (0,3% DEX), custo de gás e taxa CEX. O portfolio de ETH e USDC permanece neutro após cada par de trades.

---

## 2. Arquitetura de módulos

```
arb-domain
    └── arb-core
            └── arb-monitor
                    ├── arb-engine-eth   ← loop principal (500 ms)
                    └── arb-engine-alt   ← stub altcoins
                                └── arb-app
```

| Módulo | Responsabilidade |
|---|---|
| `arb-domain` | Modelos puros sem framework: `TradeEvent`, `TradeMetrics`, `TradeContext`, `TradeError`, `TradeDirection` |
| `arb-core` | Infraestrutura: execução on-chain, hedge CEX/DEX, inventário, métricas, dashboard |
| `arb-monitor` | Feeds de mercado: WebSocket Coinbase, radar passivo de altcoins |
| `arb-engine-eth` | Orquestrador do loop ETH/USDC: `EthArbEngine` |
| `arb-engine-alt` | Motor secundário de altcoins (stub) |
| `arb-app` | Entrypoint Spring Boot |

> `arb-domain` não tem dependências de runtime — único módulo framework-agnostic.

---

## 3. Componentes

### `TradeDirection` (arb-domain)

Enum que representa a direção da perna DEX. Substitui strings mágicas "BUY"/"SELL" em toda a interface de execução.

| Valor | Ação DEX | Ação CEX | Sinal de mercado |
|---|---|---|---|
| `DEX_BUY` | Compra ETH (USDC → ETH) | Vende ETH | cexPrice > dexPrice |
| `DEX_SELL` | Vende ETH (ETH → USDC) | Compra ETH | dexPrice > cexPrice |

```kotlin
// Helpers
direction.label     // "BUY" ou "SELL" — para logs e telemetria
direction.zeroForOne // booleano para calldata Uniswap
direction.cexSide   // lado oposto para a perna Coinbase
TradeDirection.from(cexPrice, dexPrice) // factory a partir dos preços
```

---

### `EthArbEngine` (arb-engine-eth)

Orquestrador do loop de 500 ms. Fluxo de cada ciclo:

1. Lê saldo ETH + preços CEX (em memória) e DEX (RPC)
2. Calcula spread e determina direção via `TradeDirection.from()`
3. Verifica saldo mínimo DEX (USDC para DEX_BUY, ETH para DEX_SELL)
4. Filtra: `spread > dynamicFloor` e `netProfit > minNetProfitUsd`
5. Verifica saldo CEX suficiente para a perna oposta
6. Valida saldo DEX pré-trade via `ExecutionService.checkTradeBalance()`
7. Busca preço DEX fresco (guard pré-assinatura) — cancela se spread expirou
8. Executa hedge via `HedgedExecutionService.executeHedgedTrade()`

**Proteções:**
- `GAS_RESERVE_ETH` = 0,010 ETH — DEX_SELL bloqueado se o saldo ficaria abaixo disso
- Kill-switch: cooldown de N minutos após K reverts consecutivos
- Cooldown de 10 s após cada trade executado

---

### `HedgedExecutionService` (arb-core)

Coordena as duas pernas de forma a minimizar a janela de exposição.

```
1. Submete perna DEX em thread background (retorna imediatamente)
2. Executa ordem CEX a mercado (IOC, ~100–200 ms)
3. Aguarda confirmação DEX (até 30 s)
4. Retry CEX se falhou (3×, backoff 100/300/900 ms)

Falha DEX + CEX preenchida  →  reverte posição CEX automaticamente
DEX ok + CEX não preenchida →  alerta HEDGE_SPLIT_FILL via Telegram
```

---

### `ExecutionService` (arb-core)

Execução on-chain da perna DEX.

| Método | Descrição |
|---|---|
| `executeTrade(direction, ...)` | Simulação via `eth_call` → dispatch → polling de receipt (15× 2 s) |
| `checkTradeBalance(direction, ...)` | Valida saldo, allowance e reserva de gás pré-trade |
| `fetchDexPrice()` | Preço DEX via `StateView.getSlot0()` — decodifica `sqrtPriceX96` |
| `withRetry(label, ...)` | Wrapper de resiliência: 3 tentativas, backoff 200 ms |

**Constante imutável:** `MIN_GAS_RESERVE` = 0,010 ETH — DEX_SELL bloqueado se o saldo pós-trade ficaria abaixo disso.

---

### `CoinbaseTradeClient` (arb-core/exchange)

REST client para a **Coinbase Advanced Trade API v3**.

- Autenticação: HMAC-SHA256 com chaves Legacy
- Ordens a mercado IOC (`market_market_ioc`)
- Polling de preenchimento com até 5 tentativas (200 ms entre cada)
- `getAccountBalance()` para leitura de saldos ETH e USD

---

### `CexInventoryService` (arb-core/exchange)

Cache de saldos Coinbase, atualizado após cada trade e a cada 60 s via scheduler.

---

### `InventoryService` (arb-core)

| Método / Constante | Descrição |
|---|---|
| `refreshBalances()` | Leitura atômica ETH + USDC com cache via `@Volatile` |
| `snapshot()` | `InventorySnapshot` imutável para delta pós-trade sem RPC extra |
| `calculateDynamicMinSpread()` | Floor dinâmico: `(gasCost + poolFee + minNetProfit) / tradeSize` |
| `updatePortfolioMetrics()` | `@Scheduled(60s)` — mantém `lastKnownEthPct` atualizado |

---

### `WalletManager` (arb-core)

Gerenciamento de carteira e saúde de fundos.

| Método | Descrição |
|---|---|
| `ensureStartupApprovals()` | Aprovação MAX_UINT256 para USDC, com polling de confirmação on-chain |
| `rescueRouterFunds()` | Recupera dust (USDC/ETH) preso no RouterV2 |
| `emergencyWithdraw()` | Saque completo de fundos em emergência |

---

### `CoinbasePriceFeed` (arb-monitor)

WebSocket para `wss://ws-feed.exchange.coinbase.com`. Preço CEX armazenado em `AtomicReference` — zero RPC no hot-path do evaluate().

- **Reconnect automático** — backoff exponencial (5 s → 10 s → 20 s → máx 60 s) em `onFailure` e em fechamentos não-intencionais
- **Stale guard** — `getLatestPrice()` retorna `null` se o último tick foi recebido há mais de 30 s, forçando o loop a pausar em vez de operar com preço antigo

---

### `ArbitrageMetrics` (arb-core)

Métricas thread-safe via `AtomicLong` / `AtomicReference`. Rastreia: total de trades, latência média, balances iniciais para cálculo de delta de patrimônio, sucessos/falhas de hedge.

---

### `DashboardTUI` (arb-core)

Interface terminal (ANSI). Seções exibidas:

| Seção | Conteúdo |
|---|---|
| Status | Trades executados, latência média, modo `HEDGE / PERFIL` |
| P&L hedge | Lucro acumulado (USD), P&L do último trade, contagem OK / Falhas |
| Patrimônio DEX | Inicial vs atual em ETH-equivalente, delta e variação % |
| Gas Tank | Barra colorida: OK (verde ≥ 0,02 ETH) · LOW (amarelo) · CRIT (vermelho) |
| Saldos CEX | ETH e USD disponíveis na Coinbase |
| Skips DEX_BUY | Contador e último USDC necessário que faltou |

---

## 4. Configuração

### Passo 1: arquivo `.env`

```env
BASE_RPC_URL="sua_url_rpc_base_mainnet"
WALLET_PK="sua_private_key_hex"
COINBASE_KEY_ID="campo_id_do_json_coinbase"
COINBASE_PRIVATE_KEY="campo_privateKey_do_json_coinbase"
TELEGRAM_BOT_TOKEN="token_opcional"
TELEGRAM_CHAT_ID="chat_id_opcional"
```

> As credenciais Coinbase são **obrigatórias**. O bot falha no startup com mensagem clara se não estiverem configuradas.
>
> Para gerar as chaves: Coinbase Advanced Trade → API → Criar chave do tipo **Legacy** → baixar JSON.

### Passo 2: saldo inicial e balanceamento

O bot opera nos dois sentidos, por isso é necessário saldo em **ambos os lados**:

| Lado | Onde | Para quê |
|---|---|---|
| USDC (on-chain) | Carteira DEX (EOA) | Perna DEX_BUY — comprar ETH no DEX |
| ETH (on-chain) | Carteira DEX (EOA) | Perna DEX_SELL + pagamento de gás |
| USD | Conta Coinbase | Perna CEX BUY |
| ETH | Conta Coinbase | Perna CEX SELL |

Saldo mínimo sugerido por lado: **$100–200** para que o dynamicFloor seja atingido com frequência razoável.

> **Importante:** o bot não realiza rebalanceamento automático. Se o portfólio estiver muito desbalanceado (ex: 90% ETH / 10% USDC), o bot operará apenas na direção disponível e emitirá um aviso no startup. Rebalanceie manualmente antes de iniciar.

### Passo 3: compilar e executar

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```

**Requisitos:** Java 21+ · Kotlin 2.1.20+

---

## 5. Perfis de estratégia

O bot só executa quando o spread supera o **dynamic floor**:

```
dynamicFloor = (gasCostUsd + poolFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

| Variável | Referência (Base mainnet) |
|---|---|
| `gasCostUsd` | ~$0,05 (200k gas × 0,1 gwei × preço ETH) |
| `poolFeeUsd` | 0,3% × tradeSizeUsd (pool ETH/USDC fee tier 3000) |
| `minNetProfitUsd` | configurável por perfil |

| Perfil | Tamanho/trade | Min. lucro | Spread mínimo | Frequência |
|---|---|---|---|---|
| `CONSERVATIVE` | 10% do saldo | $0,15 | ~0,70% | Baixa |
| `MODERATE` | 30% do saldo | $0,10 | ~0,47% | Média |
| `AGGRESSIVE` | 40% do saldo | $0,05 | ~0,33% | Alta |

> Spreads típicos ETH/USDC (CEX vs DEX) ficam entre 0,1% e 0,8%.

**Calibração segura:**
- Não reduza `min-net-profit-usd` abaixo de $0,05 — o custo de gás por tx é ~$0,05.
- `slippage-bps` entre 50–150: abaixo de 50 causa reverts em mercados movimentados.
- `trade-size-factor` alto (> 70%) maximiza lucro absoluto mas aumenta price impact.

---

## 6. Loop de arbitragem

```
[500 ms tick]
      │
      ▼
  ETH balance (on-chain, RPC)
  CEX price (WebSocket, em memória — zero RPC)
  DEX price (StateView.getSlot0, RPC)
      │
      ▼
  TradeDirection.from(cexPrice, dexPrice)
  spread = |CEX - DEX| / CEX
      │
      ▼
  Pré-filtros:
    ├─ saldo DEX suficiente? (USDC ≥ $10 para DEX_BUY, ETH > reserva para DEX_SELL)
    ├─ spread > dynamicFloor?
    └─ netProfit > minNetProfitUsd?
      │
      ▼
  Verificação de saldo CEX (snapshot em cache)
  Verificação de saldo DEX (checkTradeBalance)
      │
      ▼
  Guard: busca DEX price fresco — cancela se spread expirou ou inverteu
      │
      ▼
  HedgedExecutionService.executeHedgedTrade()
    ├── DEX leg (background thread)  →  ExecutionService.executeTrade()
    │     eth_call (simulação) → sendRawTransaction → polling receipt (15× 2s)
    └── CEX leg (síncrono)     →  CoinbaseTradeClient.placeMarketOrder()
          IOC a mercado → polling fill (5× 200ms)
      │
      ▼
  DEX falhou + CEX preenchida → reverter posição CEX
  DEX ok + CEX vazia          → alerta SPLIT_FILL (Telegram)
  Ambas ok                    → log lucro travado + refresh saldos
      │
      ▼
  Cooldown 10 s
  Kill-switch: K reverts → pause N min
```

---

## 7. Stack técnica

| Componente | Tecnologia |
|---|---|
| Linguagem | Kotlin 2.1.20 |
| Framework | Spring Boot 3.4.3 |
| Build | Gradle 9.3.1 (Kotlin DSL, multi-módulo) |
| JVM | Java 21 |
| Blockchain | Web3j 4.10.3 |
| CEX feed | Coinbase WebSocket `wss://ws-feed.exchange.coinbase.com` |
| CEX trading | Coinbase Advanced Trade API v3 (HMAC-SHA256) |
| DEX | Uniswap V4 PoolManager — Base mainnet (chain ID 8453) |
| Preço DEX | `StateView.getSlot0(poolId)` → decodifica `sqrtPriceX96` |
| Smart contract | `ArbitrageRouterV2.sol` (custom) |
| Notificações | Telegram Bot API (async, fail-safe) |
| HTTP | OkHttp 4.12.0 |
| Serialização | Jackson (jackson-module-kotlin) |

---

## 8. Glossário

### Arbitragem e spread

**Spread** — Diferença percentual de preço entre CEX e DEX:
```
spread = |preçoCEX - preçoDEX| / preçoCEX
```

**Arbitragem CEX/DEX** — Explorar a diferença de preço comprando no mercado mais barato e vendendo no mais caro, simultaneamente, sem exposição direcional.

**Delta-neutro** — Portfolio que não acumula risco direcional: cada compra tem uma venda correspondente no outro mercado.

**Dynamic Floor** — Spread mínimo calculado por ciclo que garante lucro real após todos os custos:
```
dynamicFloor = (gasCostUsd + poolFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

**Split fill** — Situação de risco: perna DEX confirmada mas perna CEX não preenchida. O portfolio fica com exposição direcional até resolução manual.

---

### Blockchain e rede

**Base mainnet** — L2 da Coinbase sobre o protocolo Optimism. Chain ID 8453. Gás ~10–100× mais barato que Ethereum mainnet.

**EOA** — *Externally Owned Account*. Carteira controlada por chave privada (a carteira on-chain do bot).

**eth_call** — Simulação de transação sem custo de gás. Usada para validar o swap antes de enviá-lo.

**sqrtPriceX96** — Preço interno do Uniswap V4 armazenado como `√preço × 2^96`.

**Pool fee** — Taxa paga aos provedores de liquidez a cada swap. Neste projeto: 0,3% (fee tier 3000).

**Allowance** — Permissão ERC-20 concedida ao Router para gastar USDC. Aprovada como MAX_UINT256 no startup.

**Revert** — Falha de execução on-chain. Estado revertido ao ponto anterior; gás consumido é cobrado.

---

### Segurança

**Kill-switch** — Após K reverts consecutivos, o bot entra em cooldown de N minutos. Evita consumo de gás em falhas em série.

**GAS_RESERVE_ETH** — Piso absoluto de ETH na carteira on-chain (0,010 ETH). DEX_SELL bloqueado se o saldo pós-trade ficaria abaixo disso.

**Guard de spread fresco** — Antes de assinar a transação, o bot busca um preço DEX novo. Se o spread expirou ou inverteu, o trade é cancelado sem custo.

**Stale guard (preço CEX)** — Se o WebSocket da Coinbase ficar silencioso por mais de 30 s, o preço é considerado desatualizado e os ciclos são pausados automaticamente até a reconexão.

**Erro 401 na Coinbase (WSL2)** — O WSL2 pode perder sincronia de relógio após o Windows hibernar. Como a autenticação HMAC-SHA256 usa timestamp, um drift >30 s causa HTTP 401. Corrija com:
```bash
sudo hwclock --hctosys
```
