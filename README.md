# Uniswap Arbitrage Bot

Bot de arbitragem delta-neutro entre Uniswap V4 (Base L2) e múltiplas CEXs (OKX, Binance).
Opera 24/7 identificando e capturando discrepâncias de preço entre DEX e CEX
com execução simultânea das duas pernas (hedge).

---

## Visão Geral

### O que é arbitragem delta-neutro DEX/CEX?

Preços em exchanges descentralizadas (DEX) e centralizadas (CEX) divergem constantemente devido a diferenças de liquidez, velocidade de atualização e fluxo de ordens. Quando essa divergência supera o custo total de execução (gas + pool fee + taker fee), existe uma oportunidade de arbitragem.

O bot captura essas oportunidades executando **duas pernas simultaneamente**:

```
cexPrice > dexPrice  →  compra no DEX  +  vende na CEX  (DEX_BUY)
dexPrice > cexPrice  →  vende no DEX   +  compra na CEX (DEX_SELL)
```

O resultado é **delta-neutro**: a exposição líquida ao ativo após cada trade é zero. O bot nunca acumula posição direcional — lucra exclusivamente na diferença de preço entre os dois mercados, não na valorização ou desvalorização do ativo.

### Por que Base + Uniswap V4?

- **Base** é um L2 Ethereum com taxas de gas < $0,01 por transação, tornando arbitragens de pequeno porte viáveis
- **Uniswap V4** introduz pools com hooks personalizáveis e arquitetura singleton, reduzindo overhead de execução
- A combinação permite capturar spreads a partir de ~0,15% com lucro líquido positivo

### Arquitetura Multi-CEX

O bot suporta múltiplas exchanges simultaneamente com seleção automática da melhor a cada ciclo:

- **Sem exchange "primária"**: OKX e Binance são candidatas iguais para cada par
- **Smart Order Routing (SOR) CEX**: o `BestBookCexRouter` seleciona a exchange com melhor bid (DEX_SELL) ou menor ask (DEX_BUY) com base no book real — nunca mid-price
- **Configuração por par**: tabela `pair_cex_configs` define quais exchanges são candidatas para cada par
- **Toggle por YAML**: `arbitrage.exchanges.okx.enabled` / `arbitrage.exchanges.binance.enabled` — desabilitar uma exchange remove-a de todos os pares globalmente
- **Validação no startup**: o bot falha com erro claro se nenhuma exchange estiver ativa para um par habilitado
- **OKX**: taker fee padrão de 0,05%, WebSocket estável, API REST v5 com HMAC-SHA256
- **Binance**: order book profundo para altcoins (UNI, LINK), par USDC disponível (elimina risco de base USDC/USDT)

---

## Documentação Visual

Os diagramas abaixo estão disponíveis no board Miro com detalhamento completo do fluxo:

**[Acessar board no Miro →](https://miro.com/app/board/uXjVJjgrBs4=/)**

| Diagrama | Conteúdo |
|---|---|
| **1. Arquitetura de Módulos** | Grafo de dependências entre os 7 módulos Gradle e seus componentes internos |
| **2. Fluxo Principal — ArbEngine.evaluate()** | Loop de avaliação com todos os guards, cálculo de viabilidade e despacho |
| **3. Sequência — Hedge Delta-Neutro** | Interação entre componentes durante execução: CEX + DEX, reversão automática, split fill |
| **4. Startup e Inicialização** | Boot do Spring, validação de credenciais, health checks e ativação dos feeds |
| **5. Exit Engine — Ciclo de Saída** | Flowchart completo do `ExitEngineService`: `findAllOpen` → `calcExitViability` → CAS → `closeHedgePosition` → `markClosed` |
| **6. Esquema do Banco — PostgreSQL (V1–V15)** | ERD com todas as 6 tabelas: `trade_executions`, `hedge_journal`, `pair_configs`, `pair_cex_configs`, `equity_snapshots`, `startup_runs` |
| **7. Arquitetura Completa** | Visão de sistema: módulos Gradle, APIs externas (OKX, Binance, Base RPC, Telegram), fluxos de dados e PostgreSQL |

---

## Stack Tecnológico

| Componente        | Tecnologia                        | Versão     | Papel                                              |
|-------------------|-----------------------------------|------------|----------------------------------------------------|
| Linguagem         | Kotlin                            | 2.1.20     | Linguagem principal de todo o projeto              |
| Runtime           | JVM / Java                        | 21         | Target de compilação e execução                    |
| Framework         | Spring Boot                       | 3.4.3      | IoC, lifecycle, configuração e agendamento         |
| Build             | Gradle (Kotlin DSL)               | 9.3.1      | Build multi-módulo                                 |
| Blockchain        | Web3j                             | 4.10.3     | Assinatura de tx, eth_subscribe, eth_call          |
| DEX               | Uniswap V4 / Base mainnet         | —          | Pool de liquidez on-chain (chain ID 8453)          |
| CEX               | OKX Rest API v5 (SWAP) / Binance Futures | —          | Execução PERP da perna CEX via SOR multi-CEX e feeds de preço WebSocket |
| Banco de dados    | PostgreSQL                        | 16         | Persistência de trades, hedges e boots             |
| Migrações         | Flyway                            | (via Boot) | Versionamento automático de schema                 |
| HTTP client       | OkHttp                            | 4.12.0     | Chamadas REST para OKX e RPC HTTP                  |
| Serialização      | Jackson (módulo Kotlin)           | —          | JSON de requests/responses CEX e configs           |
| Notificações      | Telegram Bot API                  | —          | Alertas de trade, erros críticos e heartbeat       |
| Smart contract    | Solidity / Foundry                | —          | `ArbitrageRouterV2.sol` — roteamento on-chain      |
| Observabilidade   | Micrometer + Actuator             | (via Boot) | Health probes, métricas Prometheus e graceful shutdown AWS ECS |
| Feature Flags     | ConfigCat SDK (Java)              | 9.4.2      | Feature flags remotas (Shadow Mode, Spot, Perp) com AutoPoll — avaliação O(1) em RAM, sem I/O no hot-path |
| API Docs          | springdoc-openapi (Swagger UI)    | 2.8.6      | Documentação interativa dos endpoints admin (`/swagger-ui.html`) |
| Log JSON          | logstash-logback-encoder          | 8.0        | Formato JSON estruturado para AWS CloudWatch (profiles `prod`/`aws`) |
| Prometheus        | Prometheus                        | 2.52.0     | Coleta e armazena séries temporais de métricas     |
| Grafana           | Grafana OSS                       | 10.4.2     | Dashboards de P&L, latência e contadores de trade  |
| Infra local       | Docker / Docker Compose           | —          | PostgreSQL, Prometheus e Grafana para dev (x86/ARM)|

---

## Features

### Execução de Arbitragem
- **Hedge delta-neutro**: executa compra/venda simultânea DEX+CEX, mantendo exposição direcional zero ao ativo
- **Dual-leg paralela**: perna DEX em background thread, perna CEX síncrona — ambas confirmadas antes de contabilizar lucro
- **Multi-par**: suporta ETH/USDC, LINK/USDC, UNI/USDC e qualquer par ERC-20/USDC configurável via banco de dados (tabelas `pair_configs` + `pair_cex_configs`) — perna DEX em USDC on-chain; perna CEX via SOR multi-CEX
- **Guard de spread fresco**: re-verifica o spread imediatamente antes de assinar a transação — protege contra stale prices

### Feature Flags Dinâmicas (Kill-Switch SPOT/PERP + Shadow Mode)

Os modos de operação são controlados via **[ConfigCat](https://app.configcat.com)** — painel web em tempo real, sem redeploy ou reinicialização do bot.

#### Flags configuradas no dashboard ConfigCat

| Flag Key            | Tipo    | Default | Descrição                                                                  |
|---------------------|---------|---------|----------------------------------------------------------------------------|
| `execution_enabled` | Boolean | `false` | `false` = Shadow Mode ativo; `true` = ordens reais despachadas             |
| `spot_enabled`      | Boolean | `false` | Habilita todos os pares/candidatos SPOT                                    |
| `perp_enabled`      | Boolean | `false` | Habilita todos os pares/candidatos PERP (contratos perpétuos)              |

#### Como funciona

- O `ConfigCatClient` roda em **AutoPoll** (intervalo: 30s) — baixa as regras em background thread
- A cada tick, `TradingModeToggleService` lê as flags da **cache em memória RAM** (O(1), zero I/O de rede no hot-path)
- **Fail-safe por design**: todos os defaults são `false`. Se a CDN do ConfigCat for inacessível ou a `CONFIGCAT_SDK_KEY` for inválida, o bot entra automaticamente em Shadow Mode sem lançar exceção
- O filtro SPOT/PERP age no início do `evaluate()`, antes de qualquer chamada de rede
- Quando todos os candidatos de um par são filtrados pelos flags, o skip é logado como `SKIP[DISABLED_MODE]`

#### Para ativar execução real

1. Acesse o [dashboard ConfigCat](https://app.configcat.com)
2. Navegue até a flag `execution_enabled`
3. Ative o toggle → salve → o bot detecta a mudança em até 30s automaticamente

### Shadow Mode (Dry-Run / Apenas Monitoramento)

O Shadow Mode permite validar a estratégia em produção **sem arriscar capital real**. O motor executa integralmente — leitura de preços, SOR CEX, cálculo de gas via oráculo EIP-1559, VWAP, deduções de taxas e verificação de `minNetProfitUsd` — mas intercepta a execução antes de despachar qualquer ordem.

**Comportamento quando `executionEnabled = false`:**

1. Todo o pipeline de avaliação roda normalmente
2. O log `TRADE_DISPATCHING` é emitido (mostra exatamente o que seria despachado)
3. O guard `[SHADOW_MODE]` intercepta antes de chamar `hedged.executePairHedgedTrade()`
4. Um log INFO é emitido com par, direção, spread e lucro líquido que **teria** sido capturado
5. O contador Prometheus `arb.shadow.opportunity.total{pair="..."}` é incrementado
6. `return` — nenhuma ordem é enviada à CEX ou blockchain
7. O cooldown entre trades **não** é resetado — o timer de execução real permanece intacto

**Ativar modo live:**

Ative a flag `execution_enabled` no [dashboard ConfigCat](https://app.configcat.com). O bot detecta a mudança em até 30s (AutoPoll), sem reinicialização.

**Exemplo de log Shadow Mode:**
```
[SHADOW_MODE] Oportunidade bloqueada (execução desabilitada) — par=ETH/USDC direção=DEX_BUY spread=0.2341% lucroLíquido=$0.47
```

> **Padrão seguro**: o bot sobe em Shadow Mode. Toda a matemática pode ser validada nos logs antes de habilitar execução real via API.

### Segurança e Proteção de Capital
- **Kill-switch automático**: desativa o engine após N reverts consecutivos (configurável: `arbitrage.max-consecutive-reverts`)
- **Simulação pre-execução**: toda transação DEX passa por `eth_call` antes do envio — reverts detectados sem custo de gás
- **Reserva de gás**: mantém ETH mínimo intocável para garantir capacidade de execução (`gasReserveEth` por par)
- **Reserva CEX mínima**: protege saldo mínimo da exchange vencedora (USDT/USDC) para cobrir variações pós-ordem (`min-cex-usd-reserve`, `min-cex-eth-reserve`)
- **Idempotência CEX via clientOrderId**: UUID gerado antes da ordem — em crash/retry nunca duplica a order na corretora
- **Cooldown entre trades**: intervalo mínimo configurável entre execuções (`cooldown-between-trades-ms`)
- **Fixes críticos PERP (V15)**: `HedgeReconciliationService` propaga `tradeType` no rollback — posições PERP órfãs são fechadas corretamente (não reabertas como SPOT)
- **Funding Rate Guard (PERP)**: trades em contratos perpétuos são avaliados com consciência do funding rate atual — `CexFundingRateService` faz polling REST a cada 60s e mantém cache em memória. A lógica é direction-aware:
  - `DEX_SELL` (LONG na CEX) → funding adverso quando `rate > 0`
  - `DEX_BUY` (SHORT na CEX) → funding adverso quando `rate < 0`
  - Se `|rate| > max_funding_rate_pct` (configurável por par/exchange via `pair_cex_configs`) → trade PERP rejeitado (`SKIP[TOXIC_FUNDING_RATE]`)
  - Se `|rate| ≤ threshold` → `fundingCostUsd` incorporado ao `dynamicFloor` (floor elevado, trade permitido)
  - Se rate desconhecido (`null`) → fail-open: assume custo zero, trade prossegue normalmente

### Preflight e Validação de Startup
- **Preflight checks modular**: 6 checks independentes executados antes do loop principal (RPC, wallet, CEX API, price feed, taker fee, viabilidade de trade size)
- **Checks críticos vs warnings**: checks críticos bloqueiam o boot; warnings alertam sem interromper
- **Verificação de taker fee real**: consulta OKX API no startup e exibe a taxa atual
- **Reconciliação de hedge órfão**: ao reiniciar, detecta ordens CEX abertas do ciclo anterior e as resolve antes de operar
- **Auto-Tuning de parâmetros no startup**: `ThresholdCalibrationRunner` (@Order 2) calibra automaticamente 3 parâmetros de cada par ativo a cada reinicialização e grava os resultados na tabela `pair_configs`:

  | Parâmetro | Algoritmo | Fonte | Fallback |
  |---|---|---|---|
  | `selfArbThresholdPct` | VWAP agredindo Ask para o trade size + spread natural + ruído 0,5% | Livro de ordens CEX (20 níveis) | 2% |
  | `cexBalanceBufferPct` | Tiers por spread: <0,1%→1,001 / <0,3%→1,005 / <0,7%→1,010 / ≥0,7%→1,015 | Spread natural do livro CEX | 1,010 |
  | `priceImpactEstPct` | `amountRaw / vReserve` onde `vReserve = liquidity / sqrtPrice` (replica a fórmula do `ArbEngine`) | Liquidez da pool Uniswap V4 via RPC | 0,5% |

  **Toggle `arbitrage.auto-tune.overwrite`** (padrão: `false`):
  - `false` → calibra apenas parâmetros que estão `NULL` no banco — preserva overrides manuais e valores de runs anteriores
  - `true` → força recalibração de todos os parâmetros a cada startup, sobrescrevendo qualquer valor existente

  ```yaml
  arbitrage:
    auto-tune:
      overwrite: false
  ```

  Para definir um override manual: atualize o valor via SQL — com `overwrite: false`, o runner respeitará e ignorará a calibração para aquele parâmetro, emitindo `[AUTO-TUNING] override manual respeitado` no log.

### Persistência e Rastreabilidade
- **Histórico de trades em PostgreSQL**: cada execução é gravada assincronamente (fire-and-forget) sem impactar latência do loop
- **Versionamento de schema com Flyway**: migrações versionadas, rollback seguro
- **HedgeJournal em PostgreSQL**: registro durável de ordens CEX pendentes — sobrevive a crashes e reinicializações
- **Tabela de startup runs**: rastreia cada inicialização com resultado dos preflight checks
- **Snapshots de equity no startup**: tabela `equity_snapshots` registra saldo DEX (USDC + ETH + tokens de cada par ativo), saldo CEX (ETH + USDT + tokens de cada par ativo) e patrimônio total em USD a cada restart — permite rastrear evolução do capital entre sessões
- **Configuração de pares em PostgreSQL**: tabela `pair_configs` substitui o bloco YAML — adicionar, editar ou desativar pares sem alterar código
- **Campos V15 no hedge_journal**: `trade_type`, `status` (OPEN/CLOSING/CLOSED), `accumulated_funding_fees`, `exit_dex_price`, `exit_cex_price`

### Inventário e Rebalanceamento
- **Pool USDC compartilhado (lock-free)**: `SharedUsdcReserve` usa AtomicLong + CAS para arbitrar USDC (DEX) entre engines concorrentes sem locks
- **Rebalanceamento automático CEX**: verifica periodicamente (padrão: 5 min) se o portfólio está desequilibrado e corrige via ordem de mercado na CEX (USDT)
- **Target allocation configurável**: define a % alvo ETH/USDT na CEX (`inventory.rebalance.target-eth-pct`)
- **Floor dinâmico por trade**: calcula spread mínimo necessário considerando gas real, pool fee do par e taker fee OKX em tempo real

### Exit Engine (Máquina de Saída)

O Exit Engine monitora posições abertas e as fecha automaticamente quando o spread reverter e o P&L mínimo for atingido.

- **Monitoramento automático**: verifica posições `OPEN` no `hedge_journal` a cada 5s via `@Scheduled(fixedDelay)`
- **Viabilidade de saída**: calcula `reverseSpread` usando `PoolStateReader` (DEX) e order book reverso da CEX — desconta gas, pool fee e `accumulated_funding_fees`
- **CAS atômico**: `compareAndSetClosing()` garante idempotência — apenas um worker fecha cada posição mesmo em restart durante o fechamento
- **Reversão segura PERP**: `closeHedgePosition()` propaga `tradeType=PERP` para fechar o contrato existente com `posSide` oposto (OKX SWAP), não abrindo nova posição
- **Máquina de estados**: `OPEN → CLOSING → CLOSED` — `CLOSING` é o "lock" do CAS; posições presas em CLOSING por mais de 60s são revertidas para `OPEN`
- **Stop de segurança**: posições `OPEN` por mais de 1h são fechadas independente do P&L (`max-position-age-ms`)
- **Guard split fill**: posições com `filled=false` (perna CEX não executada) são ignoradas — evita fechar uma posição que nunca foi aberta

Configuração em `application.yml` sob `arbitrage.exit.*`.

### Gestão de Gas e Nonce (EIP-1559)

A execução on-chain utiliza infraestrutura dedicada para gas e nonce, evitando overpayment e race conditions em execução multi-par concorrente.

- **`GasPriceOracle`**: calcula `maxFeePerGas = baseFee × 2 + priorityFee` com teto de 10 gwei — acompanha spikes sem overpayment em blocos normais
- **`NonceManager`**: gerencia nonce atômico via `ReentrantLock` — elimina race condition onde duas threads obtinham o mesmo nonce via `eth_getTransactionCount`, causando descarte de tx pela rede
- **Re-sincronização automática**: se uma tx for rejeitada por nonce inválido, o `NonceManager` re-sincroniza com a chain antes de retentar
- **Inicialização no startup**: o `StartupHealthCheck` inicializa o `NonceManager` após o check de RPC — garante que o nonce inicial é lido com RPC já validado

### OKX PERP — Sizing por Contrato (`ctVal`)

Ordens PERP na OKX requerem que o tamanho (`sz`) seja expresso em **contratos**, não em tokens.

- **`contractValueCache`**: cache lazy (`ConcurrentHashMap`) que busca o `ctVal` (valor em token por contrato) via `/api/v5/public/instruments` na primeira ordem de cada instrumento
- **Conversão**: `sz = floor(tokenAmount / ctVal)` — ex: `ctVal=0.01 ETH/contrato` para ETH-USDT-SWAP → 0,5 ETH resulta em `sz=50`
- **`reduceOnly=true`**: todas as ordens de fechamento PERP usam `reduceOnly` — impede abertura de nova posição caso o estado da conta divirja do estado do bot
- **`getTakerFeeRate(instType, instId)`**: fee SWAP obtida separadamente da fee SPOT — evita subestimativa do custo em 50% (SWAP ~0,05% vs SPOT pode diferir)

### FundingFeeAccumulatorService

Serviço background que mantém o campo `accumulated_funding_fees` atualizado no `hedge_journal`.

- **`@Scheduled` a cada 30min**: consulta `/api/v5/account/bills?type=8` (funding fees) na OKX
- **Acumulação por posição**: soma as fees pagas desde a abertura de cada hedge e persiste no banco
- **Impacto no Exit Engine**: o `calcExitViability` desconta as funding fees acumuladas do P&L de saída — sem este serviço, o bot calculava P&L incorreto para posições longas abertas
- **Hot-path safe**: corre exclusivamente em background via `@Scheduled`, não bloqueia `ArbEngine` nem `HedgedExecutionService`

### Observabilidade (Prometheus + Grafana)

O bot exporta métricas reais via **Micrometer + Actuator** no endpoint `/actuator/prometheus`.

Health probes disponíveis para AWS ECS/ALB:

| Endpoint | Uso recomendado |
|---|---|
| `GET /actuator/health/liveness` | ALB Target Group health check — indica se o processo está vivo |
| `GET /actuator/health/readiness` | ECS task readiness probe — indica se o bot está pronto para receber tráfego |
| `GET /actuator/prometheus` | Prometheus scrape endpoint |

| Métrica | Tipo | Tags | Descrição |
|---|---|---|---|
| `arb.trade.latency` | Timer | `pair`, `type` | Latência ponta-a-ponta por par e tipo de trade |
| `arb.trade.success.total` | Counter | `pair`, `type` | Trades executados com sucesso |
| `arb.trade.revert.total` | Counter | `pair`, `reason`, `type` | Falhas/reverts por motivo |
| `arb.session.pnl.usd` | Gauge | — | P&L líquido acumulado da sessão em USD |
| `arb.shadow.opportunity.total` | Counter | `pair` | Oportunidades lucrativas bloqueadas pelo Shadow Mode (todos os guards passaram, execução desabilitada) |

O Gauge `arb.session.pnl.usd` lê diretamente do `AtomicReference` interno — zero overhead extra sobre o rastreamento já existente.

Para subir a stack de observabilidade local:

```bash
docker compose -f docker/docker-compose.x86.yml up -d
```

- **Prometheus** → `http://localhost:9090` (raspa `/actuator/prometheus` a cada 5s)
- **Grafana** → `http://localhost:3000` (login: `admin`/`admin`)

No Grafana: **Add data source → Prometheus → URL: `http://prometheus:9090`** → Save & Test.

### Monitoramento
- **Notificações Telegram**: alerta em cada trade executado com lucro, spread capturado, hash da tx e patrimônio atualizado
- **Heartbeat diagnóstico**: emite métricas periódicas de equity e latência (configurável, desligado por padrão)
- **Structured logging**: eventos em JSON — `TRADE_DISPATCHING`, `[SHADOW_MODE]`, `TRADE_REVERT`, `HEDGE_SUCCESS` — para ingestão em log aggregators
- **Skip logging**: loga o motivo de cada tick descartado — `SKIP[NO_CEX_PRICE]`, `SKIP[NO_DEX_PRICE]`, `SKIP[ZERO_SIZE]`, `SKIP[FLOOR]`, `SKIP[MARGIN]`, `SKIP[DISABLED_MODE]` — controlável via YAML

### Configuração e Operação
- **Taker fee dinâmica**: `CexFeeProvider` busca fee real da OKX com cache de 1h — elimina configuração manual
- **Toggle por par**: cada par tem `enabled` independente na tabela `pair_configs` — `UPDATE ... SET enabled = false` + restart desativa com zero overhead
- **Trade size fixo ou proporcional**: cada par pode ter tamanho fixo em USD (`trade_size_usd`) ou proporcional ao saldo disponível

---

## Fluxo de Execução

O diagrama abaixo mostra o caminho completo de uma oportunidade de arbitragem, desde a detecção até a persistência:

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                         ArbEngine.evaluate()                                │
│                         (tick a cada N ms)                                  │
└────────────────────────────────┬────────────────────────────────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │         Coleta de Preços             │
              │  dexPrice  ← UniswapDexPriceFeed     │
              │  cexPrice  ← OkxPriceFeed            │
              │  (ambos via WebSocket — zero RPC)    │
              └──────────────────┬──────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │       Cálculo de Spread              │
              │  rawSpread = |cex - dex| / dex       │
              │  direction = TradeDirection.from()   │
              └──────────────────┬──────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │        Guards de Viabilidade         │
              │  • spread ≥ dynamicFloor?            │
              │  • saldo ETH > gasReserve?           │
              │  • saldo USDC > minQuoteToBuy?       │
              │  • saldo CEX suficiente?             │
              │  • kill-switch ativo?                │
              └──────────────────┬──────────────────┘
                    falha ↙               ↘ passa
              [descarta tick]    ┌─────────▼──────────────┐
                                 │  Guard de Spread Fresco │
                                 │  Re-lê preços e valida  │
                                 │  (protege stale price)  │
                                 └─────────┬──────────────┘
                                           │
                                 ┌─────────▼──────────────┐
                                 │   TRADE_DISPATCHING     │
                                 │   (log JSON emitido)    │
                                 └─────────┬──────────────┘
                                           │
                               ┌───────────▼─────────────────┐
                               │     Shadow Mode guard        │
                               │  isExecutionEnabled?         │
                               └────────┬──────────┬─────────┘
                           false ↙                 ↘ true
                    [log SHADOW_MODE]   ┌───────────▼──────────┐
                    [counter Prometheus]│ metrics.recordTrade() │
                    [return]            │ lastTradeTime = now   │
                                        └───────────┬──────────┘
                                                    │
                        ┌──────────────────▼──────────────────────┐
                        │        HedgedExecutionService            │
                        │                                          │
                        │  ┌─────────────────┐  ┌──────────────┐  │
                        │  │  Perna DEX      │  │  Perna CEX   │  │
                        │  │  (background)   │  │  (síncrona)  │  │
                        │  │  simulação →    │  │  OKX REST    │  │
                        │  │  assina tx →    │  │  POST /order │  │
                        │  │  eth_sendRaw    │  │  clOrdId     │  │
                        │  └────────┬────────┘  └──────┬───────┘  │
                        │           │    aguarda ambas  │          │
                        │           └─────────┬─────────┘          │
                        └─────────────────────┼────────────────────┘
                                              │
                               ┌──────────────▼──────────────┐
                               │  Resultado do Hedge          │
                               │  • sucesso → netProfitUsd   │
                               │  • falha DEX → reverte CEX  │
                               │  • split fill → alerta TG   │
                               └──────────────┬──────────────┘
                                              │
                         ┌────────────────────▼────────────────────┐
                         │              Pós-Trade                   │
                         │                                          │
                         │  ┌──────────────┐  ┌──────────────────┐ │
                         │  │  PostgreSQL  │  │  Telegram        │ │
                         │  │  TradeRecord │  │  notificação     │ │
                         │  │  (async)     │  │  profit + txHash │ │
                         │  └──────────────┘  └──────────────────┘ │
                         │  ┌──────────────┐                        │
                         │  │  Cooldown    │                        │
                         │  │  (N ms)      │                        │
                         │  └──────────────┘                        │
                         └─────────────────────────────────────────┘
```

---

## Cálculo do dynamicFloor

O `dynamicFloor` é o spread mínimo (em %) que um trade precisa apresentar para que o bot tente executá-lo. Ele é recalculado a cada tick com base nos custos reais daquela execução.

### Fórmula

```
dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

| Componente         | Origem                                              | Exemplo (trade $200)  |
|--------------------|-----------------------------------------------------|-----------------------|
| `gasCostUsd`       | `gasPrice × gasLimit` estimado em USD               | $0,08                 |
| `poolFeeUsd`       | `tradeSizeUsd × poolFeePct` (0,05% para pool 500)   | $0,10                 |
| `cexFeeUsd`        | `tradeSizeUsd × okxTakerFeePct` (0,05%)             | $0,10                 |
| `minNetProfitUsd`  | Configurado por par (`min-net-profit-usd`)          | $0,10                 |
| **Total**          |                                                     | **$0,38**             |

```
dynamicFloor = $0,38 / $200 = 0,19%
```

Portanto, neste exemplo o spread observado precisa ser **≥ 0,19%** para que o trade seja despachado. Spreads menores geram um `SKIP[FLOOR]` nos logs (com o gap em %) e o tick é descartado.

> **Fallback**: se `tradeSizeUsd ≤ 0` (saldo insuficiente para calcular), o bot usa `MIN_SPREAD_PCT = 0,15%` como piso absoluto.

---

## Arquitetura

### Módulos

| Módulo            | Responsabilidade                                                                                           |
|-------------------|------------------------------------------------------------------------------------------------------------|
| `arb-domain`      | Modelos de domínio puros: `TradeEvent`, `TradeMetrics`, `TradeContext`, `TradeError`, `TradeDirection`     |
| `arb-cex`         | Clientes CEX: `OkxTradeClient` (HMAC-SHA256, ctVal PERP), `BinanceTradeClient`, `CexInventoryService`, `FundingFeeAccumulatorService`, interface `CexTradeClient` |
| `arb-core`        | Infraestrutura: `WalletManager`, `ExecutionService`, `HedgedExecutionService`, `GasPriceOracle`, `NonceManager`, `TradingModeToggleService` (lê flags do ConfigCat via `ConfigCatConfig`), `InventoryService`, `DashboardTUI`, `TelegramService`, `ArbitrageMetrics` (Micrometer), preflight checks |
| `arb-engine`      | Motor genérico multi-par (`ArbEngine`) — instanciado por par via `PairEngineConfig`                       |
| `arb-persistence` | PostgreSQL + Flyway: `TradeJpaEntity`, `HedgeEntryJpaEntity`, `TradeRecordingService`                     |
| `arb-monitor`     | Feeds de mercado: `OkxPriceFeed` (WebSocket CEX), `UniswapDexPriceFeed` (eth_subscribe DEX), `DiagnosticHeartbeat` |
| `arb-app`         | Entrypoint Spring Boot: `ArbitrageApplication`, `PairEngineConfig`, `OpenApiConfig`, `logback-spring.xml` |

### Grafo de Dependências

```
arb-domain ← arb-cex ← arb-core ← arb-monitor ← arb-engine ← arb-app
                                                               arb-persistence ← arb-app
```

Cada módulo depende apenas dos módulos abaixo dele no grafo. `arb-domain` não possui dependências externas — contém apenas modelos puros Kotlin. `arb-app` é o único ponto de composição final; ele conhece todos os módulos e conecta os beans via Spring.

---

## Pré-requisitos

Antes de rodar o bot, verifique os itens abaixo:

| Requisito                        | Detalhes                                                                                                |
|----------------------------------|---------------------------------------------------------------------------------------------------------|
| **JDK 21+**                      | O projeto compila e roda em Java 21. Recomendado: Eclipse Temurin ou GraalVM CE 21                     |
| **Docker e Docker Compose**      | Para subir PostgreSQL localmente via `docker compose -f docker/docker-compose.x86.yml up -d`. Versão mínima: Compose v2 |
| **Conta OKX com API Key**        | API Key do tipo **Trade** com permissões de leitura e execução de ordens Spot. Anote key, secret e passphrase |
| **Carteira Base com ETH e USDC** | Carteira EOA com chave privada exportável. Saldo recomendado: ≥ 0,05 ETH para gas + USDC para trading (DEX) + USDT na OKX (CEX) |
| **URL RPC Base**                 | Endpoint HTTP ou WSS da rede Base (chain ID 8453). Recomendado: Alchemy, Infura ou nó próprio          |
| **Telegram Bot (opcional)**      | Crie um bot via @BotFather e obtenha token + chat ID para receber notificações                          |

> **Atenção**: a chave privada da carteira (`WALLET_PK`) é usada para assinar transações on-chain. Nunca a compartilhe ou inclua em repositórios. Use variáveis de ambiente ou um secrets manager.

---

## Preflight Checks

O `StartupHealthCheck` executa 6 verificações independentes antes de iniciar o loop de arbitragem. O resultado de cada check é exibido nos logs de startup e gravado no PostgreSQL.

| Check                    | O que verifica                                                          | Crítico? |
|--------------------------|-------------------------------------------------------------------------|----------|
| **RPC Connectivity**     | Conecta ao endpoint Base e lê o número do bloco atual                  | Sim      |
| **Wallet Balance**       | Confirma que a carteira tem ETH suficiente para ao menos uma execução   | Sim      |
| **CEX API**              | Autentica na OKX e consulta saldos ETH e USDT — valida key, secret e passphrase | Sim      |
| **Price Feed**           | Aguarda o primeiro tick de preço DEX e CEX — confirma feeds ativos      | Sim      |
| **Taker Fee**            | Busca a taker fee real da OKX e compara com `okx.taker-fee-pct`        | Não      |
| **Trade Size Viability** | Calcula se o trade size configurado gera lucro líquido positivo         | Não      |

- Checks marcados como **Crítico = Sim** bloqueiam o boot — o app não inicia até que sejam resolvidos
- Checks não-críticos geram um **warning** nos logs mas não impedem a operação
- Se `okx.taker-fee-pct` estiver subestimado em relação à taxa real, o check de taker fee emite alerta para evitar subestimação do floor

---

## Infraestrutura Local (Docker)

Os arquivos Compose ficam em `docker/` com variantes para cada arquitetura:

| Arquivo                        | Plataforma                        | Serviços                            |
|--------------------------------|-----------------------------------|-------------------------------------|
| `docker/docker-compose.x86.yml` | x86-64 (Intel/AMD)               | postgres · prometheus · grafana     |
| `docker/docker-compose.arm.yml` | ARM64 (Apple Silicon, Graviton)  | postgres · prometheus · grafana     |

```bash
# x86 (Intel/AMD)
docker compose -f docker/docker-compose.x86.yml up -d

# ARM64 (Apple Silicon / AWS Graviton)
docker compose -f docker/docker-compose.arm.yml up -d
```

| Serviço       | URL local                        | Credenciais         |
|---------------|----------------------------------|---------------------|
| PostgreSQL    | `localhost:5432`                 | `arbbot` / `arbbot` |
| Prometheus    | `http://localhost:9090`          | —                   |
| Grafana       | `http://localhost:3000`          | `admin` / `admin`   |

O Prometheus raspa `/actuator/prometheus` a cada 5s (configurado em `docker/prometheus.yml`). No Grafana, adicione o datasource: **Connections → Data Sources → Prometheus → URL `http://prometheus:9090`**.

As variáveis de conexão ficam em `.env.example` — copie para `.env` e preencha.

### Alternativa: Supabase (sem Docker)

Caso prefira usar o [Supabase](https://supabase.com) como banco gerenciado, o projeto inclui o profile `supabase` que sobrescreve apenas o datasource.

> **Atenção:** use sempre o **connection pooler** do Supabase (hostname `aws-0-REGION.pooler.supabase.com`) — o hostname direto (`db.*.supabase.co`) só resolve IPv6 e não funciona em WSL2 nem em muitos ambientes de servidor.

Adicione ao `.env`:

```env
SUPABASE_URL=jdbc:postgresql://aws-0-REGION.pooler.supabase.com:5432/postgres
SUPABASE_USER=postgres.<project-ref>
SUPABASE_PASSWORD=sua-senha
```

Execute com o profile ativo:

```bash
SPRING_PROFILES_ACTIVE=supabase ./gradlew :arb-app:bootRun
```

---

## Configuração Rápida

### Variáveis de Ambiente (`.env`)

```env
BASE_RPC_URL=https://mainnet.base.org
WALLET_PK=0x...sua_chave_privada...

# OKX (obrigatório se arbitrage.exchanges.okx.enabled=true)
OKX_API_KEY=...
OKX_SECRET_KEY=...
OKX_PASSPHRASE=...

# Binance (obrigatório se arbitrage.exchanges.binance.enabled=true)
BINANCE_API_KEY=...       # opcional — apenas se Binance habilitada
BINANCE_SECRET_KEY=...    # opcional — apenas se Binance habilitada

# ConfigCat — Feature Flags (obrigatório)
# Obtenha em: app.configcat.com → seu produto → SDK Key
CONFIGCAT_SDK_KEY=...

TELEGRAM_BOT_TOKEN=...   # opcional
TELEGRAM_CHAT_ID=...     # opcional
DB_URL=jdbc:postgresql://localhost:5432/arbbot
DB_USER=arbbot
DB_PASSWORD=...
```

> **Ao menos uma exchange deve estar habilitada** (`arbitrage.exchanges.okx.enabled=true` ou `arbitrage.exchanges.binance.enabled=true`). O bot falhará no startup com mensagem clara se nenhuma exchange ativa for encontrada para um par habilitado.

### Onboarding Automático de Pares (API)

O `PairOnboardingController` permite adicionar um novo par ao bot com **um único comando REST**, sem manipulação manual de SQL:

```
POST /api/admin/pairs/onboard?symbol=LINK
```

O endpoint executa automaticamente:
1. **Descoberta de metadados do token**: símbolo, endereço na Base, decimais (via adapter configurável — ex: CoinGecko)
2. **Descoberta de suporte CEX**: verifica quais exchanges cadastradas (OKX, Binance) suportam o par `SYMBOL/USDC`
3. **Criação do `PairConfig`**: persiste na tabela `pair_configs` com `enabled=false` (sempre inativo até revisão manual)
4. **Criação dos `pair_cex_configs`**: registra todas as exchanges que suportam o par

**Resposta de sucesso (HTTP 201):**
```json
{
  "pairId": "LINK/USDC",
  "message": "Par criado com enabled=false. Revise os parâmetros e ative via SQL.",
  "cexCount": 2
}
```

**Erros comuns:**
- `422 Unprocessable Entity` — token ilíquido, não encontrado, ou nenhuma CEX suporta o par
- `409 Conflict` — par já existe no banco

Após o onboarding, revise os parâmetros na tabela `pair_configs` e ative o par:

```sql
UPDATE pair_configs
SET enabled = true, min_net_profit_usd = 0.15, trade_size_usd = 150
WHERE id = 'LINK/USDC';
```

> **Arquitetura**: implementado via Hexagonal Architecture — `OnboardNewPairUseCase` (Application) orquestra três ports: `TokenMetadataPort`, `CexDiscoveryPort` e `PairConfigPersistencePort`. Os adapters de infra ficam em `arb-app`; o domínio é puro e testável sem Spring.

### Gerenciar Pares (banco de dados)

Os pares de arbitragem são configurados em duas tabelas:
- `pair_configs`: parâmetros do par (tokens, pool V4, tamanhos, thresholds)
- `pair_cex_configs`: exchanges candidatas para cada par — sem hierarquia primária/secundária

Não é necessário alterar o `application.yml` para adicionar, editar ou desativar pares.

> **Atenção:** a perna DEX usa USDC on-chain (Base); a perna CEX usa USDT (OKX) ou USDC (Binance).
> O `product_id` em `pair_cex_configs` deve usar o formato da exchange: `ETH-USDT` (OKX) ou `ETHUSDT` (Binance).

#### Adicionar novo par

```sql
INSERT INTO pair_configs (
    id, enabled,
    base_symbol, base_address, base_decimals,
    quote_symbol, quote_address, quote_decimals,
    pool_fee, pool_tick_spacing, hooks_address,
    cex_trading_product_id, cex_price_feed_product_id, cex_base_decimals,
    gas_reserve_eth, min_quote_to_buy, min_cex_quote_reserve, min_cex_base_reserve,
    tick_interval_ms, trade_size_usd, min_net_profit_usd
) VALUES (
    'MEUTOKEN/USDC', true,
    'MEUTOKEN', '0x...endereço_na_base...', 18,
    'USDC', '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913', 6,
    500, 10, '0x0000000000000000000000000000000000000000',
    'MEUTOKEN-USDT', 'MEUTOKEN-USDT', 2,
    0.010, 20.00, 20.00, 0,
    2000, 100.00, 0.10
);
-- price_impact_est_pct, cex_balance_buffer_pct e self_arb_threshold_pct são omitidos
-- intencionalmente: ficam NULL e são auto-calibrados pelo ThresholdCalibrationRunner
-- no próximo startup. Para forçar um valor manual, defina via UPDATE após o INSERT.
```

Após inserir o par, configure as exchanges candidatas em `pair_cex_configs`:

```sql
-- Exchange OKX (sempre disponível quando okx.enabled=true)
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
VALUES ('MEUTOKEN/USDC', 'OKX', 'MEUTOKEN-USDT');

-- Adicionar Binance como candidata adicional (quando binance.enabled=true)
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
VALUES ('MEUTOKEN/USDC', 'BINANCE', 'MEUTOKENUSDT');
-- O CexRouter selecionará automaticamente a melhor exchange a cada ciclo.
```

#### Editar parâmetro

```sql
UPDATE pair_configs
SET min_net_profit_usd = 0.20, tick_interval_ms = 1000
WHERE id = 'MEUTOKEN/USDC';
```

#### Desativar par

```sql
UPDATE pair_configs SET enabled = false WHERE id = 'MEUTOKEN/USDC';
```

Em todos os casos: aplique o SQL e **reinicie o bot** para que a mudança tenha efeito.

> **Antes de habilitar um novo par:** confirme que a pool V4 existe na Base com `pool_fee` e `pool_tick_spacing` corretos, e que o produto `MEUTOKEN-USDT` existe no OKX Spot.

### Build e Execução

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```

---

## Monitoramento em Produção

### Logs JSON estruturados

O bot emite eventos de log com campos padronizados para facilitar ingestão em stacks de observabilidade (ELK, Loki, Datadog, etc.):

| Evento                  | Quando é emitido                                              | Campos-chave                                   |
|-------------------------|---------------------------------------------------------------|------------------------------------------------|
| `TRADE_DISPATCHING`     | Todos os guards passaram — trade será executado (ou interceptado pelo Shadow Mode) | `pair`, `direction`, `spread`, `tradeSizeUsd`  |
| `[SHADOW_MODE]`         | Oportunidade barrada pelo Shadow Mode (`executionEnabled=false`) — todos os guards passaram | `par`, `direção`, `spread%`, `lucroLíquido$` |
| `HEDGE_SUCCESS`         | Ambas as pernas confirmadas com sucesso                       | `netProfitUsd`, `dexTxHash`, `cexOrderId`      |
| `TRADE_REVERT`          | Transação DEX revertida on-chain                              | `revertReason`, `consecutiveReverts`           |
| `HEDGE_PARTIAL_FILL`    | CEX preencheu parcialmente a ordem (split fill)               | `filledQty`, `requestedQty`, `alertSent`       |
| `KILL_SWITCH_ACTIVATED` | Limite de reverts consecutivos atingido                       | `maxReverts`, `lastRevertReason`               |
| `PREFLIGHT_RESULT`      | Resultado de cada check no startup                            | `checkName`, `passed`, `critical`, `message`   |
| `HEARTBEAT`             | Emitido periodicamente pelo `DiagnosticHeartbeat`             | `equity`, `latencyMs`, `tradesTotal`, `uptime` |

### Skip logging

Quando ativo (`arbitrage.logging.skip-logs-enabled: true`), o bot emite um log `SKIP[*]` a cada tick descartado, deixando claro por qual motivo o trade não foi executado. Todos os eventos têm rate-limit configurável para evitar spam em ticks de alta frequência.

| Evento              | Motivo                                                                 |
|---------------------|------------------------------------------------------------------------|
| `SKIP[NO_CEX_PRICE]`    | Feed de preço OKX indisponível — WebSocket desconectado ou sem dados  |
| `SKIP[NO_DEX_PRICE]`    | Preço DEX indisponível — sem dado WebSocket nem resposta RPC           |
| `SKIP[ZERO_SIZE]`       | Trade size calculado é zero — saldo insuficiente para o fator definido |
| `SKIP[FLOOR]`           | Spread abaixo do piso dinâmico — inclui o gap em % para diagnóstico   |
| `SKIP[MARGIN]`          | Lucro líquido abaixo do mínimo — detalha custo, impacto e lucro bruto |
| `SKIP[DISABLED_MODE]`   | Todos os candidatos CEX do par foram filtrados pelo kill-switch SPOT/PERP |

Exemplo de saída:

```
SKIP[NO_CEX_PRICE][ETH/USDC]  preço CEX (ETH-USDT) indisponível — aguardando feed OKX
SKIP[NO_DEX_PRICE][ETH/USDC]  preço DEX indisponível — sem dado WebSocket nem RPC
SKIP[ZERO_SIZE][ETH/USDC]     tradeSizeBase=0 — saldo disponível insuficiente para o fator configurado
SKIP[FLOOR][ETH/USDC]  side=SELL  spread=0.0102%  floor=0.0318%  gap=-0.0216%
SKIP[MARGIN][ETH/USDC]  side=BUY  spread=0.0412%  bruto=$0.18 ≤ custo=$0.22  │ impacto≈$0.04 líq=$-0.08
```

Configuração no `application.yml`:

```yaml
arbitrage:
  logging:
    skip-logs-enabled: true       # false → silencia todos os SKIP[*]
    skip-log-interval-ms: 5000    # rate-limit entre logs repetidos do mesmo motivo (ms)
    status-log-interval-ms: 60000 # rate-limit para "Aguardando saldo" (ms)
```

### Telegram

Quando configurado, o bot envia mensagens para o chat em:
- Cada trade executado com sucesso (lucro, spread capturado, hash da tx e saldo atualizado)
- Ativação do kill-switch
- Split fill detectado
- Erro crítico não tratado

### Heartbeat diagnóstico

O `DiagnosticHeartbeat` emite um resumo periódico de métricas no log e, opcionalmente, via Telegram:

```yaml
diagnostic:
  heartbeat:
    enabled: true
    interval-ms: 60000   # a cada 1 minuto
```

Campos emitidos: equity total (DEX + CEX), latência média do loop, número de trades na sessão, tempo de uptime.

### Kill-switch

O engine possui um mecanismo de parada automática por segurança:

```yaml
arbitrage:
  max-consecutive-reverts: 3   # desativa após 3 reverts seguidos
```

Quando ativado, o engine para de despachar trades e emite `KILL_SWITCH_ACTIVATED` no log e Telegram. Para reativar, é necessário reiniciar o processo após investigar a causa dos reverts.

### Reconciliação de hedges órfãos

A cada reinicialização, o `StartupHealthCheck` consulta o PostgreSQL em busca de hedges marcados como pendentes (perna CEX aberta sem confirmação da perna DEX). Cada hedge órfão é resolvido — cancelamento ou compensação — antes que o loop de arbitragem seja iniciado, evitando posições abertas acidentais.

> O `StartupHealthCheck` também inicializa o `NonceManager` nesta fase, garantindo que o nonce on-chain é sincronizado com o RPC já validado antes do primeiro trade.

---

## Implantação AWS (ECS / Docker)

### Health Probes (ALB + ECS)

Configure o Target Group do ALB e o ECS task definition com os endpoints abaixo:

| Probe | Endpoint | Uso |
|---|---|---|
| **Liveness** | `GET /actuator/health/liveness` | ALB health check — 2xx = instância saudável |
| **Readiness** | `GET /actuator/health/readiness` | ECS readiness — 2xx = task pronta para receber tráfego |

Ambos retornam `{"status":"UP"}` / `{"status":"DOWN"}` e estão habilitados por padrão. Nenhuma configuração adicional é necessária.

### Graceful Shutdown

O bot implementa graceful shutdown compatível com ECS `stopTask` (SIGTERM → SIGKILL):

1. ECS envia `SIGTERM` → Tomcat para de aceitar novas requisições HTTP
2. Spring aguarda até **30s** para que trades em andamento (`executePairHedgedTrade`) completem
3. O `ThreadPoolTaskExecutor` drena a fila de `TradeResultEvent` antes de encerrar
4. O `ThreadPoolTaskScheduler` aguarda o ciclo `evaluate()` em andamento terminar
5. Após 30s (ou quando as threads esvaziam) o contexto Spring é destruído normalmente
6. ECS envia `SIGKILL` apenas se o processo não terminar dentro do `stopTimeout` do task definition

> Configure `stopTimeout: 60` no ECS task definition para dar margem ao grace period de 30s.

### Logs JSON para AWS CloudWatch

Ative o perfil `aws` ou `prod` para que os logs sejam emitidos em JSON estruturado, compatível com CloudWatch Logs Insights:

```bash
# Via variável de ambiente no ECS task definition
SPRING_PROFILES_ACTIVE=aws
```

Exemplo de log JSON emitido:

```json
{
  "@timestamp": "2026-03-25T14:32:01.234Z",
  "level": "INFO",
  "logger_name": "com.uniswap.lab.engine.ArbEngine",
  "message": "HEDGE_SUCCESS pair=ETH/USDC netProfitUsd=0.42",
  "tradeId": "a3f2b1c0d4e5...",
  "pairId": "ETH/USDC",
  "direction": "DEX_BUY"
}
```

Campos MDC disponíveis como campos de primeiro nível no JSON (queryáveis via CloudWatch Insights):
- `tradeId` — UUID do hedge
- `pairId` — par de arbitragem (ex: `ETH/USDC`)
- `direction` — direção do trade (`DEX_BUY` / `DEX_SELL`)

> Em dev/local (profiles `default`, `supabase`, etc.), os logs continuam em texto plano legível — sem necessidade de configuração adicional.

### Swagger UI (Admin API)

Interface interativa para os endpoints de administração:

| URL | Conteúdo |
|---|---|
| `GET /swagger-ui.html` | UI Swagger (navegador) |
| `GET /v3/api-docs/admin-api` | OpenAPI 3 spec em JSON |

Endpoints documentados:

| Controller | Endpoints |
|---|---|
| `TradingModeAdminController` | `GET /trading-mode`, `POST /trading-mode/spot`, `POST /trading-mode/perp`, `POST /trading-mode/execution` |
| `PairOnboardingController` | `POST /pairs/onboard?symbol=LINK` |
| `PairSizingController` | endpoints de sizing por par |

Todos sob o prefixo `/api/admin/`.

> O Swagger escaneia exclusivamente o pacote `com.uniswap.lab.app.web.controller` — endpoints internos do Spring (Actuator, etc.) não aparecem no schema.
