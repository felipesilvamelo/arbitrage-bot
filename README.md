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
| `arb-monitor` | [README](arb-monitor/README.md) | Marketfeeds (WebSocket), Heartbeat e Telegram. |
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
- **URL RPC Base** (Alchemy, Infura ou nó próprio).

---

## Bot Caçador — Descoberta Autônoma de Mercados

O **Bot Caçador** (`MarketDiscoveryJob`) varre automaticamente os top tokens por volume 24h nas CEXs ativas, onboarda novos pares e inicia seus engines **em runtime sem reinicialização**.

### Como funciona

```
MarketDiscoveryJob (@Scheduled, 4h)
      │
      ├── BinanceTradeClient.fetchTopTokensByVolume()  →  GET /api/v3/ticker/24hr
      └── OkxTradeClient.fetchTopTokensByVolume()      →  GET /api/v5/market/tickers
            │
            ▼
      Merge por símbolo (deduplication) + filtro de stablecoins/ETH/BTC
            │
            ▼
      PairConfigProvider.allConfiguredPairs() → skipa pares já configurados
            │
            ▼ (para cada token novo)
      OnboardNewPairUseCase.execute(autoEnabled=true)
            │
            ├── TokenMetadataPort   → endereço on-chain + fee tier via CoinGecko
            ├── RestCexDiscoveryAdapter → verifica par ativo na OKX e/ou Binance
            └── PairConfigPersistencePort → salva com enabled=true
                  │
                  ▼ (publica NewPairDiscoveredEvent)
      PairEngineConfig.startTrackingForPair() [HOT-RELOAD]
            │
            ├── UniswapDexPriceFeed.registerPairs() → adiciona poolId ao WebSocket DEX
            ├── BinanceOrderBookFeed.addSymbolsAndReconnect() → WebSocket CEX atualizado
            ├── CexFundingRateService.registerPerpCandidate()
            └── Cria ArbEngine/AltArbEngine/PerpArbEngine e agenda thread dedicada
```

### Ativação

```env
# .env
AUTO_DISCOVERY_ENABLED=true
AUTO_DISCOVERY_TOP_N=30
AUTO_DISCOVERY_INST_TYPE=SPOT
AUTO_DISCOVERY_INTERVAL_MS=14400000  # 4 horas
```

```yaml
# application-arbitrage.yml (valores padrão)
arbitrage:
  auto-discovery:
    enabled: ${AUTO_DISCOVERY_ENABLED:false}
    top-n: 30
    inst-type: SPOT
    interval-ms: 14400000
    initial-delay-ms: 60000
    exclude-symbols: [USDC, USDT, BUSD, DAI, ETH, BTC, WETH, WBTC, ...]
```

> **Segurança**: desabilitado por padrão. Nenhuma thread ou requisição extra é alocada quando `enabled=false`. Os pares são validados contra as CEXs ativas antes do onboarding.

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
BASE_RPC_URL=...
WALLET_PK=...
OKX_API_KEY=...
CONFIGCAT_SDK_KEY=...
DB_URL=jdbc:postgresql://localhost:5432/arbbot

# Habilita o adapter Uniswap V3 (desativado por padrão)
UNISWAP_V3_ENABLED=false

# Bot Caçador — descoberta autônoma de mercados (desabilitado por padrão)
AUTO_DISCOVERY_ENABLED=false
```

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
