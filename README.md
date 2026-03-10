# Uniswap Arbitrage Bot

Bot de arbitragem delta-neutro entre Uniswap V4 (Base L2) e OKX.
Opera 24/7 identificando e capturando discrepâncias de preço entre DEX e CEX
com execução simultânea das duas pernas (hedge). Desenvolvido em Kotlin + Spring Boot.

## Features

### Execução de Arbitragem
- **Hedge delta-neutro**: executa compra/venda simultânea DEX+CEX, mantendo exposição direcional zero ao ativo
- **Dual-leg paralela**: perna DEX em background thread, perna CEX síncrona — ambas confirmadas antes de contabilizar lucro
- **Multi-par**: suporta ETH/USDC, LINK/USDC, UNI/USDC e qualquer par ERC-20/USDC configurável via YAML
- **Guard de spread fresco**: re-verifica o spread imediatamente antes de assinar a transação — protege contra stale prices

### Segurança e Proteção de Capital
- **Kill-switch automático**: desativa o engine após N reverts consecutivos (configurável: `arbitrage.max-consecutive-reverts`)
- **Simulação pré-execução**: toda transação DEX é simulada antes do envio — reverts detectados sem custo de gás
- **Reserva de gás**: mantém ETH mínimo intocável por par para garantir capacidade de execução (`gas-reserve-eth`)
- **Reserva CEX mínima**: protege saldo mínimo OKX para cobrir variações pós-ordem (`min-cex-usd-reserve`, `min-cex-eth-reserve`)
- **Idempotência CEX via clientOrderId**: identificador único gerado antes da ordem — em crash/retry nunca duplica a order na corretora
- **Cooldown entre trades**: intervalo mínimo configurável entre execuções (`cooldown-between-trades-ms`)

### Preflight e Validação de Startup
- **Preflight checks modulares**: 6 checks independentes executados antes do loop principal (RPC, wallet, CEX API, price feed, taker fee, viabilidade de trade size)
- **Checks críticos vs warnings**: checks críticos bloqueiam o boot; warnings alertam sem interromper
- **Verificação de taker fee real**: consulta OKX API no startup e valida que a taxa configurada corresponde à real
- **Reconciliação de hedge órfão**: ao reiniciar, detecta ordens CEX abertas do ciclo anterior e as resolve antes de operar

### Persistência e Rastreabilidade
- **Histórico de trades em PostgreSQL**: cada execução é gravada assincronamente (fire-and-forget) sem impactar a latência do loop
- **Versionamento de schema com Flyway**: migrações versionadas, aplicadas automaticamente no boot
- **Registro durável de hedges pendentes**: ordens CEX em aberto sobrevivem a crashes e reinicializações via PostgreSQL
- **Rastreamento de inicializações**: cada boot é registrado com o resultado de todos os preflight checks

### Inventário e Rebalanceamento
- **Pool USDC compartilhado (lock-free)**: USDC é arbitrado entre engines concorrentes sem contenção nem locks
- **Rebalanceamento automático CEX**: verifica periodicamente (padrão: 5 min) se o portfólio está desequilibrado e corrige via ordem de mercado na CEX sem toque no DEX
- **Target allocation configurável**: define a % alvo ETH/USDC por par (`inventory.rebalance.target-eth-pct`)
- **Floor dinâmico por trade**: calcula spread mínimo necessário considerando gas real, pool fee do par e taker fee OKX em tempo real

### Monitoramento
- **Notificações Telegram**: alerta em cada trade executado com lucro, spread capturado, hash da tx e patrimônio atualizado
- **Heartbeat diagnóstico**: emite métricas periódicas de equity e latência (configurável, desligado por padrão)
- **Structured logging**: eventos-chave (`TRADE_DISPATCHING`, `TRADE_REVERT`, `HEDGE_SUCCESS`) para ingestão em log aggregators

### Configuração e Operação
- **Perfis de estratégia**: `CONSERVATIVE` / `MODERATE` / `AGGRESSIVE` — ajustam trade size, lucro mínimo e slippage tolerance
- **Taker fee dinâmica**: fee real da OKX é buscada via API com cache de 1h — elimina configuração manual
- **Toggle por par**: cada par tem `enabled: true/false` independente com zero overhead quando desativado
- **Trade size fixo ou proporcional**: cada par pode ter tamanho fixo em USD (`trade-size-usd`) ou proporcional ao saldo disponível

## Arquitetura

| Módulo           | Responsabilidade                                                              |
|------------------|-------------------------------------------------------------------------------|
| `arb-domain`     | Entidades de domínio puras (DDD): Trade, HedgeEntry, interfaces de repositório |
| `arb-cex`        | Integração OKX: execução de ordens, consulta de saldos e taker fee            |
| `arb-core`       | Serviços de execução, inventário, rebalanceamento e preflight checks           |
| `arb-monitor`    | Feeds de preço: WebSocket OKX (CEX) e eventos on-chain DEX                    |
| `arb-engine`     | Engine de arbitragem multi-par — uma instância por par configurado             |
| `arb-persistence`| PostgreSQL + Flyway: adaptadores JPA, migrações de schema                     |
| `arb-app`        | Bootstrap Spring Boot, configuração de pares, entrypoint                       |

## Infraestrutura Local (Docker)

O projeto inclui `docker-compose.yml` com PostgreSQL 16 e Adminer para desenvolvimento local.

```bash
docker compose up -d
```

- PostgreSQL disponível em `localhost:5432` (banco: `arbbot`, usuário: `arbbot`)
- Adminer (interface web) disponível em `http://localhost:8080`

As variáveis de conexão ficam em `.env.example` — copie para `.env` e preencha.

## Configuração Rápida

### 1. Variáveis de Ambiente (`.env`)

| Variável              | Descrição                                      | Obrigatório |
|-----------------------|------------------------------------------------|-------------|
| `BASE_RPC_URL`        | URL RPC da rede Base (HTTP ou WSS)             | Sim         |
| `WALLET_PK`           | Chave privada da carteira DEX (hex, com `0x`)  | Sim         |
| `OKX_API_KEY`         | API Key da conta OKX (tipo: Trade)             | Sim         |
| `OKX_SECRET_KEY`      | Secret Key gerado ao criar a API Key OKX       | Sim         |
| `OKX_PASSPHRASE`      | Passphrase definida ao criar a API Key OKX     | Sim         |
| `TELEGRAM_BOT_TOKEN`  | Token do bot Telegram para notificações        | Não         |
| `TELEGRAM_CHAT_ID`    | Chat ID do Telegram para receber alertas       | Não         |
| `DB_URL`              | JDBC URL do PostgreSQL                         | Sim         |
| `DB_USER`             | Usuário do banco de dados                      | Sim         |
| `DB_PASSWORD`         | Senha do banco de dados                        | Sim         |

### 2. Banco de Dados

O schema é criado e migrado automaticamente pelo Flyway no boot — nenhuma ação manual necessária.
Para ambiente local, suba o PostgreSQL via Docker Compose (ver seção acima).

### 3. Compilar e Executar

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```

Requisitos: Java 21+ · Kotlin 2.1+

### 4. Adicionar um Novo Par (application.yml)

```yaml
arbitrage:
  multi-pair:
    pairs:
      - id: "MEUTOKEN/USDC"
        enabled: true
        base-token:
          symbol:   "MEUTOKEN"
          address:  "0x..."
          decimals: 18
        quote-token:
          symbol:   "USDC"
          address:  "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913"
          decimals: 6
        pool-fee:          500
        pool-tick-spacing: 10
        hooks-address:     "0x0000000000000000000000000000000000000000"
        cex-trading-product-id:    "MEUTOKEN-USDC"
        cex-price-feed-product-id: "MEUTOKEN-USDC"
        gas-reserve-eth:       0.010
        min-quote-to-buy:      20.00
        min-cex-quote-reserve: 20.00
        min-cex-base-reserve:  0
        tick-interval-ms:      2000
        min-net-profit-usd:    0.10
```

> **Antes de habilitar um novo par:** confirme que a pool V4 existe na Base com o `pool-fee` e `pool-tick-spacing` corretos, e que o produto CEX existe no OKX Spot.
