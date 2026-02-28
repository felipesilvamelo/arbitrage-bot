# arb-engine — Arquitetura do Motor de Arbitragem Multi-Module

Motor de arbitragem de alta performance CEX/DEX escrito em **Kotlin + Spring Boot 3 + Gradle (Kotlin DSL)**, operando sobre a **Uniswap V4 na Base mainnet**. Compara continuamente o preço spot do Coinbase (CEX) com o preço da pool ETH/USDC no PoolManager V4 (DEX) e executa trades de arbitragem, além de possuir funções ativas de gerenciamento de inventário e observabilidade.

---

## Sumário

1. [Visão Geral da Nova Arquitetura](#1-visão-geral-da-nova-arquitetura)
2. [Estrutura de Módulos](#2-estrutura-de-módulos)
3. [Guia de Configuração e Inicialização](#3-guia-de-configuração-e-inicialização)
4. [Lógica de Rebalanceamento Inicial (Startup)](#4-lógica-de-rebalanceamento-inicial-startup)
5. [Lógica de Execução e Stack Técnica](#5-lógica-de-execução-e-stack-técnica)

---

## 1. Visão Geral da Nova Arquitetura

O sistema foi inteiramente migrado para o modelo **Gradle Kotlin DSL (Multi-Module)**. A nova arquitetura isola o domínio técnico da lógica de estratégia de negociação, prevenindo dependências circulares e aprimorando a performance de componentes independentes (ex: WebSockets vs. Loops de Arbitragem).

A aplicação baseia-se em um entrypoint central no módulo `:arb-app` que aciona os subserviços configurados por `@Value` via variáveis de ambiente. 

---

## 2. Estrutura de Módulos

| Módulo | Descrição | Componentes Principais |
|---|---|---|
| `:arb-core` | Núcleo de infraestrutura técnica e de Web3, regras financeiras brutas e conectores. | `ExecutionService`, `InventoryService`, `BlockchainConfig`, `ArbitrageMetrics` |
| `:arb-monitor` | Camada de observabilidade e precificação de mercado externa, totalmente isolada das estratégias. | `CoinbasePriceFeed` (WebSocket), `DiagnosticHeartbeat`, `WatchlistMonitor` |
| `:arb-engine-eth` | Motor principal de alta frequência focado no par `ETH/USDC` (Tick: 500ms). | `EthArbEngine` |
| `:arb-engine-alt` | Motor secundário (Sniper) para tokens alternativos (Tick: 2s). | `AltArbEngine` |
| `:arb-app` | Entrypoint do Spring Boot. Orquestra as dependências e contém os recursos estáticos. | `ArbitrageApplication`, `DashboardTUI`, `application.yml` |

---

## 3. Guia de Configuração e Inicialização

O sistema foi desenhado para **Zero Trust** com as chaves locais; os segredos não são expostos no código fonte. 

### Passo 1: Arquivo `.env` local
Na raiz do projeto (mesmo diretório do `build.gradle.kts`), crie um arquivo `.env` para carregar as credenciais da blockchain.

```env
BASE_RPC_URL="sua_url_alchemy_ou_infura"
WALLET_PK="sua_private_key_aqui"
```
*Dica: O `BlockchainConfig` no módulo core irá puxá-los via interpolação no Spring Boot.*

### Passo 2: Configuração da Estratégia (`application.yml`)
Localizado em `arb-app/src/main/resources/application.yml`. Controles vitais:

```yaml
arbitrage:
  inventory:
    auto-rebalance-at-startup: true
    target-eth-pct: 0.30          # Rebalanceia para 30% ETH / 70% USDC no início
    rebalance-threshold-pct: 0.15 # Tolera até 15% de desvio antes de rebalancear
  strategy:
    buy-enabled: true
```

### Passo 3: Compilar e Executar
Como migramos para o Gradle, utilize o wrapper incluso para garantir compatibilidade com o Java 21+ e Kotlin 2.1+:

```bash
# 1. Compilar todo o projeto
./gradlew clean build -x test

# 2. Executar a aplicação
./gradlew :arb-app:bootRun
```

---

## 4. Lógica de Rebalanceamento Inicial (Startup)

Antes de engatilhar o loop de arbitragem agressiva de `500ms`, o motor passa por uma rotina inteligente de startup:

1. **Auto-Approve / Resgate:** O `ExecutionService` garante que os tokens estejam com allowance no V4 PoolManager e resgata poeira (dust) presa no Router.
2. **Avaliação de Inventário:** O `InventoryService` cruza os valores do CEX (Coinbase) com o balanço local. Se o patrimônio desviar da meta (ex: 92% em USDC quando a meta é 30% em ETH), ele programa um rebalanceamento de utilidade.
3. **Execução Resiliente (Fallback de Liquidez):** 
   - O bot executará um Swap de utilidade pela pool mais profunda (`0.3% / 3000 fee`) tolerando um slippage forçado de **5%** (500 bps).
   - Se o tamanho do pacote exceder a liquidez de ticks da Uniswap V4, a transação reverterá localmente na simulação (eth_call) de forma silenciosa e o bot ativará o modo de contingência: cortará a ordem pela metade e fará uma nova tentativa antes de desistir.
4. **Ignição:** Somente após resolver essas pendências a variável `startupComplete` se torna `true`, liberando a máquina de lucro.

---

## 5. Lógica de Execução e Stack Técnica

- **Blockchain Engine:** Web3j 4.10.x
- **Framework:** Spring Boot 3.4.x / Kotlin 2.1.20 (Coroutines + Async Schedulers)
- **CEX Provider:** Coinbase Pro WebSockets API (JSON stream)
- **Smart Contracts:** Integração com Uniswap V4 (PoolManager nativo) na Base L2. O sistema interage com o `ArbitrageRouterV2.sol`.
- **Preço DEX Seguro:** A leitura do preço spot on-chain é extraída decodificando o `sqrtPriceX96` fornecido pela `StateView.getSlot0(poolId)`.

A arquitetura Multi-Module previne falhas em cascata: caso o WebSocket da Coinbase trave o thread do `arb-monitor`, o agendador do `arb-engine-eth` continua vivo operando via referências atômicas em memória, aguardando pacientemente a recuperação sem drenar requisições do RPC da Alchemy.
