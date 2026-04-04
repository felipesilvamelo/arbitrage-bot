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

O resultado é **delta-neutro**: a exposição líquida ao ativo após cada trade é zero. O bot nunca acumula posição direcional — lucra exclusivamente na diferença de preço entre os dois mercados.

### Por que Base + Uniswap V4?

- **Base** é um L2 Ethereum com taxas de gas < $0,01 por transação, tornando arbitragens de pequeno porte viáveis.
- **Uniswap V4** introduz pools com hooks personalizáveis e arquitetura singleton, reduzindo overhead de execução.
- A combinação permite capturar spreads a partir de ~0,15% com lucro líquido positivo.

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
| `arb-core` | [README](arb-core/README.md) | Infra, Feature Flags, Nonce/Gas management e Shadow Mode. |
| `arb-cex` | [README](arb-cex/README.md) | Integração com OKX/Binance, Sizing PERP e Rebalanceamento. |
| `arb-monitor` | [README](arb-monitor/README.md) | Marketfeeds (WebSocket), Heartbeat e Telegram. |
| `arb-persistence` | [README](arb-persistence/README.md) | PostgreSQL, Flyway e gerenciamento manual de pares (SQL). |
| `arb-domain` | [README](arb-domain/README.md) | Modelos de domínio puros e interfaces (Ports). |

---

## Stack Tecnológico

| Componente | Tecnologia | Versão | Papel |
|---|---|---|---|
| Linguagem | Kotlin | 2.1.20 | Linguagem principal |
| Framework | Spring Boot | 3.4.3 | Lifecycle e IoC |
| Blockchain | Web3j | 4.10.3 | Execução on-chain |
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
