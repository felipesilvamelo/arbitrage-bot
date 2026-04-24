# Uniswap Arbitrage Bot

Bot de arbitragem delta-neutro entre múltiplas DEXs na Base L2 (Uniswap V4, Uniswap V3) e CEXs (OKX, Binance).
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

O resultado é **delta-neutro**: a exposição líquida ao ativo após cada trade é zero. O bot nunca acumula posição direcional — lucra exclusivamente na diferença de preço entre os dois mercados.

### Por que Base + Multi-Protocol DEX?

- **Base** é um L2 Ethereum com taxas de gas < $0,01 por transação, tornando arbitragens de pequeno porte viáveis.
- **Uniswap V4** é o protocolo padrão: hooks personalizáveis, arquitetura singleton e menor overhead de execução.
- **Uniswap V3** é suportado para pares ERC-20 (LINK, UNI, cbETH etc.) via toggle YAML — ativa pools V3 independentemente do V4.
- A combinação permite capturar spreads a partir de ~0,15% com lucro líquido positivo.

### Roteamento Multi-Protocol DEX

Cada par de arbitragem tem um campo `dexProtocol` (`UNISWAP_V4` | `UNISWAP_V3`) que direciona automaticamente toda a lógica de execução, precificação e verificação de saldo para o adapter correto.

```
PairConfig.dexProtocol
        │
        ▼
DexAdapterRegistry.forPair(pair)
        │
        ├── UNISWAP_V4 → UniswapV4DexAdapter → ExecutionService + PoolStateReader (existente)
        └── UNISWAP_V3 → UniswapV3DexAdapter → SwapRouter02.exactInputSingle() (sem deadline)
```

**Novo protocolo = novo bean que implementa `DexSwapPort`.** O registry descobre automaticamente — zero mudança nos engines ou no `HedgedExecutionService`.

---

## Documentação Visual

Os diagramas abaixo estão disponíveis no board Miro com detalhamento completo do fluxo:

**[Acessar board no Miro →](https://miro.com/app/board/uXjVJjgrBs4=/)**

| Diagrama | Conteúdo |
|---|---|
| **1. Arquitetura de Módulos** | Grafo de dependências entre os 7 módulos Gradle |
| **2. Fluxo Principal** | Loop de avaliação `ArbEngine.evaluate()` |
| **3. Sequência — Hedge** | Interação entre componentes durante execução |
| **4. Startup e Inicialização** | Boot do Spring, validação de credenciais |
| **5. Exit Engine** | Ciclo de fechamento de posições |
| **6. Esquema do Banco** | ERD com as tabelas do PostgreSQL |

---

## Arquitetura Modular

O projeto é dividido em módulos Gradle para garantir separação de responsabilidades. Clique nos links abaixo para ver a documentação detalhada de cada módulo:

| Módulo | Documentação | Responsabilidade |
|---|---|---|
| `arb-app` | [README](arb-app/README.md) | Entrypoint Spring Boot, Admin API e Onboarding. |
| `arb-engine` | [README](arb-engine/README.md) | Motor de execução, `dynamicFloor`, Exit Engine e Auto-tuning. |
| `arb-core` | [README](arb-core/README.md) | Infra, DEX Adapters (V4/V3), Nonce/Gas management e Shadow Mode. |
| `arb-cex` | [README](arb-cex/README.md) | Integração com OKX/Binance, Sizing PERP e Rebalanceamento. |
| `arb-monitor` | [README](arb-monitor/README.md) | Marketfeeds (WebSocket), Heartbeat e notificações multi-canal (Telegram/Discord). |
| `arb-persistence` | [README](arb-persistence/README.md) | PostgreSQL, Flyway e gerenciamento manual de pares (SQL). |
| `arb-domain` | [README](arb-domain/README.md) | Modelos de domínio puros, DexSwapPort e interfaces (Ports). |

---

## Stack Tecnológico

| Componente | Tecnologia | Versão | Papel |
|---|---|---|---|
| Linguagem | Kotlin | 2.1.20 | Linguagem principal |
| Framework | Spring Boot | 3.4.3 | Lifecycle e IoC |
| Blockchain | Web3j | 4.10.3 | Execução on-chain |
| DEX V4 | Uniswap V4 (Base) | — | Protocolo padrão — contrato customizado `executeArbi()` |
| DEX V3 | Uniswap V3 SwapRouter02 | — | Protocolo alternativo — `exactInputSingle` sem deadline |
| Banco de dados | PostgreSQL | 16 | Persistência de trades |
| Feature Flags | ConfigCat | 9.4.2 | Shadow Mode e Kill-switches |
| Observabilidade | Prometheus + Grafana | — | Métricas e Dashboards |
| Analytics SQL | Metabase | 0.59+ | Dashboard de validação de estratégia (shadow mode) |

---

## Pré-requisitos

- **JDK 21+** (Eclipse Temurin ou GraalVM recomendado).
- **Docker e Docker Compose** (para infraestrutura local).
- **Conta OKX/Binance** com API Key de Trade.
- **Carteira Base** com saldo em ETH (gas) e USDC (DEX).
- **URL RPC Base** (Chainstack recomendado — modelo por request, previsível; Infura ou QuickNode também funcionam).

---

## Configuração e Operação

### 1. Infraestrutura Local (Docker)

```bash
# x86 (Intel/AMD)
docker compose -f docker/docker-compose.x86.yml up -d

# ARM64 (Apple Silicon / AWS Graviton)
docker compose -f docker/docker-compose.arm.yml up -d
```
Serviços: PostgreSQL (`5432`), Prometheus (`9090`), Grafana (`3000`), Metabase (`3100`).

> **Metabase** — dashboard SQL de validação de estratégia em shadow mode.
> Acesse `http://localhost:3100` (credenciais no `.env`: `METABASE_EMAIL` / `METABASE_PASSWORD`).
> O dashboard cbBTC/USDC (`/dashboard/2`) expõe P&L, basis perp vs DEX, dominância de funding e hold time.

### 2. Variáveis de Ambiente (`.env`)

Copie `.env.example` para `.env` e configure:
```env
BASE_RPC_URL=https://base-mainnet.core.chainstack.com/SEU_TOKEN   # Chainstack: endpoint HTTPS do node Base (WSS derivado automaticamente)
DISPATCH_RPC_URL=https://rpc.mevblocker.io                        # MEV Blocker (suporta Base L2). Flashbots NÃO suporta Base.
WALLET_PK=...
OKX_API_KEY=...
CONFIGCAT_SDK_KEY=...
DB_URL=jdbc:postgresql://localhost:5432/arbbot

# Habilita o adapter Uniswap V3 (desativado por padrão)
UNISWAP_V3_ENABLED=false

# Alertas multi-canal (opcionais)
TELEGRAM_BOT_TOKEN=...
TELEGRAM_CHAT_ID=...
DISCORD_WEBHOOK_URL=https://discord.com/api/webhooks/ID/TOKEN
```

#### Alertas Multi-Canal (Telegram / Discord)

A camada de notificação segue o padrão _port & adapter_: `AlertNotifier` (core) → `AlertChannel` (app). Cada canal é ativado independentemente em `application-arbitrage.yml`:

```yaml
alerts:
  telegram:
    enabled: true
    bot-token: ${TELEGRAM_BOT_TOKEN:}
    chat-id:   ${TELEGRAM_CHAT_ID:}
  discord:
    enabled: true
    webhook-url: ${DISCORD_WEBHOOK_URL:}
```

É seguro manter ambos ativos — o `AlertNotificationService` faz fan-out assíncrono, isola falhas por canal e traduz HTML→Markdown no canal do Discord.

#### Ativando pools Uniswap V3

Cada pool é ativada individualmente via `dex_protocol` na tabela `pair_configs`.
O adapter V3 só é instanciado quando `UNISWAP_V3_ENABLED=true`. Se algum par tiver
`dex_protocol='UNISWAP_V3'` e o adapter estiver desativado, o boot falha com mensagem clara.

```sql
-- Ativar um par em V3 (ex: LINK/USDC)
UPDATE pair_configs SET dex_protocol = 'UNISWAP_V3' WHERE id = 'LINK/USDC';
```

### 3. Build e Execução

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```

---

## Monitoramento e Implantação

###Logs estruturados
O bot emite eventos em JSON (`HEDGE_SUCCESS`, `TRADE_REVERT`, `PREFLIGHT_RESULT`) queryáveis via CloudWatch Insights.

### Implantação AWS (ECS)
Configurado para graceful shutdown (30s) e health probes:
- `GET /actuator/health/liveness`
- `GET /actuator/health/readiness`
- `GET /actuator/prometheus`

---

## Segurança e Proteção
- **Shadow Mode**: Valide a estratégia sem risco de capital real (veja [arb-core](arb-core/README.md)). Script de validação SQL: [`docs/cbbtc_strategy_validation.sql`](docs/cbbtc_strategy_validation.sql).
- **Kill-switch**: Desativação automática após N reverts (veja [arb-engine](arb-engine/README.md)).
- **Reserva de Gás**: Mantém saldo mínimo de ETH intocável.
- **ETH nativo bloqueado no V3**: Pares com `baseIsNativeEth=true` retornam falha segura no adapter V3 — nenhuma exceção unchecked propaga para o hot-path.

---

## Alavancagem PERP (Onda 2 — Leverage 2x)

O bot opera posições PERP com alavancagem configurável por par (default 2x em todos os PERPs).
A alavancagem é um atributo do `pair_cex_configs` (coluna `leverage`, migration `V33`),
aplicado no startup via `CexLeverageEnforcerCheck` que chama `setLeverage(productId, leverage)`
por instrumento PERP em cada exchange (OKX via `/api/v5/account/set-leverage`, Binance via
`POST /fapi/v1/leverage` + `POST /fapi/v1/marginType = CROSSED`).

### Matemática de margem

Toda validação de saldo CEX em PERP agora divide o nocional pela alavancagem:

```
required_margin = (tradeSize × cexAsk × bufferMultiplier) / leverage + minCexQuoteReserve
```

Com 2x, `$10.000` de nocional exige ~`$5.000` de margem (em vez de ~$10.000 em 1x),
liberando capital CEX para redeploy em USDC no lado DEX. SPOT **ignora** leverage —
continua exigindo saldo físico do quote ou base token (não há margin trading em SPOT).

Sanitização defensiva: `leverage <= 0` é coerced para `1` em `PerpMarginService` e
`CexInventoryService` para evitar divisão por zero em caso de schema quebrado.

### Controles de Risco (obrigatório antes de 2x em produção)

Para operar com alavancagem, o bot monitora a saúde da conta CEX em background e bloqueia
entradas sob margem crítica — **exits nunca são bloqueados**, por mandato da constituição
delta-neutra (interromper unwind piora o delta-break).

| Componente | Função |
|---|---|
| `CexAccountHealthService` | Snapshot `accountEquity / maintenanceMargin / marginRatio` a cada 30s por exchange (`initialDelay=0`) |
| `PerpMarginHealthCheck` | Bloqueia `PerpArbEngine.evaluate()` quando `marginRatio < 0.30` (threshold `arbitrage.risk.min_free_margin_ratio`), snapshot stale, ou grace pós-boot esgotado |
| `MarginCriticalKillSwitchListener` | Aciona `GlobalKillSwitch.trip()` quando `marginRatio < 0.15` (close-all PERPs). Idempotente — eventos subsequentes são no-op |
| `MarginAlertListener` | Alertas Telegram WARNING/CRITICAL com deduplicação 5 min por exchange |
| `CexAccountHealthMetrics` | Gauges Prometheus `arb.cex.{equity.usd, margin_ratio, free_margin_pct, unrealized_pnl.usd}` por exchange |

**Semântica do `marginRatio` (unificada Onda 2):** ambas OKX e Binance reportam na
mesma escala — `1 - (mmr / equity)`, onde `1.0 = 0% utilizado` e `0.0 = liquidação
iminente`. O campo `mgnRatio` bruto da OKX é **ignorado** (escala aberta, incompatível
com threshold único).

**Invariante `inv.20`:** `marginRatio < threshold` ⇒ `canOpenNewPosition() = false`,
**mas** `isExitAllowed() = true` sempre. Validado em `PerpMarginHealthCheckTest`
e `HedgedExecutionServiceInvariantTest.inv20`.

**Invariante `inv.21` (anti-stale):** snapshot mais antigo que `max_snapshot_age_ms`
(default 150s = 5× refresh) é tratado como ausente → bloqueia entradas. Sem snapshot
após `startup_grace_ms` (default 60s) de boot → também bloqueia. Exits permanecem
permitidos mesmo sob staleness.

**Gate de risco em shadow mode:** `evaluateRiskGuards()` é aplicado mesmo em shadow
mode — o backtest sintético reflete o gate de produção para evitar viés otimista em
métricas de P&L teórico.

### Variáveis de configuração

```properties
arbitrage.risk.min_free_margin_ratio=0.30    # threshold de bloqueio de entradas
arbitrage.risk.warning_margin_ratio=0.30     # alerta Telegram WARNING
arbitrage.risk.critical_margin_ratio=0.15    # alerta CRITICAL + kill-switch
arbitrage.risk.alert_dedup_window_ms=300000  # 5 min
arbitrage.risk.max_snapshot_age_ms=150000    # snapshot > 150s → stale (bloqueia)
arbitrage.risk.startup_grace_ms=60000        # janela pós-boot sem snapshot
```

### Alterando a alavancagem de um par

```sql
-- Ajustar leverage de um par PERP individual (ex: 3x em ETH/USDC)
UPDATE pair_cex_configs SET leverage = 3
 WHERE pair_id = 'ETH/USDC' AND exchange_id = 'OKX' AND trade_type = 'PERP';
```

A próxima reinicialização propaga o valor via `setLeverage` na CEX e as validações de
margem passam a usar o novo divisor. Pares SPOT ignoram a coluna.

---

## Hardening de Funding e Sizing (Guards por Par)

Além dos limites globais em `application-arbitrage.yml`, cada par pode sobrepor os seguintes
guards via `arbitrage.multi-pair.pairs[].*` (ou colunas equivalentes em `pair_configs`):

| Campo | Default | Guard |
|---|---|---|
| `maxBookSlippageBps` | `10` | Slippage máximo tolerado no book da CEX ao dimensionar o trade. Pares altcoins com spread mais amplo devem aumentar para evitar `NO_LIQUIDITY` em oportunidades reais. |
| `selfArbBookDepthRatio` | `0.9` | Fração máxima da liquidez (dentro de `maxBookSlippageBps`) que o trade pode consumir antes de ser bloqueado como `SELF_ARB_RISK` no hot-path. |
| `perpFundingGuardPct` | `null` → usa `arbitrage.exit.perp-funding-guard-pct` | Override por par do limite dinâmico de funding fees acumuladas (% do nocional) que dispara `PERP_EMERGENCY_CLOSE`. |

**Fail-closed per-product:** `CexFundingRateService` expõe `hasRateForProduct()` e
`isRegisteredPerp()`. Em `PerpArbEngine.resolveMarginCosts()`, se o produto é candidato
PERP registrado mas o cache ainda não possui o rate **deste produto específico**, o trade
é bloqueado com `FUNDING_CACHE_COLD`. Granularidade per-product: o warm-up de ETH-USDT-SWAP
não libera LINK-USDT-SWAP cujo rate pode ter falhado. Produtos não-PERP mantêm fail-open.

A racional completa e alternativas consideradas estão no ADR em
[`docs/architecture.md#adr--hardening-de-funding-threshold-e-position-sizing`](docs/architecture.md#adr--hardening-de-funding-threshold-e-position-sizing).

---

## Roadmap DEX

| Prioridade | Protocolo | Status | Notas |
|---|---|---|---|
| ✅ Produção | Uniswap V4 (Base) | **Ativo** | Protocolo padrão — hook customizado `executeArbi()` |
| ✅ Disponível | Uniswap V3 (Base) | **Toggle via YAML** | SwapRouter02 — ERC-20 only, sem ETH nativo |
| 🔜 Próximo | **Aerodrome Finance** | Planejado | AMM nativo da Base — pool V2 + CL (concentrated liquidity) |
| 🔮 Futuro | Curve / Velodrome | Backlog | Pools estáveis de baixo slippage para stablecoins |

### Por que Aerodrome será o próximo?

O Aerodrome é o maior AMM por TVL na rede Base e opera sobre o modelo Velodrome V2 (fork do Solidly).
Sua arquitetura requer um adapter distinto do V3/V4 por três razões:

1. **Seletor de função diferente**: pools V2 usam `swapExactTokensForTokens()`; pools CL (concentradas) usam uma interface similar ao V3 mas com fee tier diferente — nenhum dos dois é compatível com o SwapRouter02.
2. **Roteamento via `AerodromeRouter`**: o router nativo agrupa rotas e calcula os amounts internamente — não há seleção manual de pool.
3. **Precificação via `getAmountOut()`**: não há `slot0()` — o preço marginal é calculado via chamada ao router, exigindo um `fetchPrice()` customizado.

**Esforço estimado:** 1–2 dias de implementação, seguindo exatamente o mesmo padrão do `UniswapV3DexAdapter` — criar um `AerodromeDexAdapter : DexSwapPort` e o `DexAdapterRegistry` o registra automaticamente.
