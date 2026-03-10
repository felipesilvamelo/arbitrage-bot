# Uniswap Arbitrage Bot

Bot de arbitragem delta-neutro entre Uniswap V4 (Base L2) e OKX.
Opera 24/7 identificando e capturando discrepâncias de preço entre DEX e CEX
com execução simultânea das duas pernas (hedge).

## Features

### Execução de Arbitragem
- **Hedge delta-neutro**: executa compra/venda simultânea DEX+CEX, mantendo exposição direcional zero ao ativo
- **Dual-leg paralela**: perna DEX em background thread, perna CEX síncrona — ambas confirmadas antes de contabilizar lucro
- **Multi-par**: suporta ETH/USDC, LINK/USDC, UNI/USDC e qualquer par ERC-20/USDC configurável via YAML
- **Guard de spread fresco**: re-verifica o spread imediatamente antes de assinar a transação — protege contra stale prices

### Segurança e Proteção de Capital
- **Kill-switch automático**: desativa o engine após N reverts consecutivos (configurável: `arbitrage.max-consecutive-reverts`)
- **Simulação pre-execução**: toda transação DEX passa por `eth_call` antes do envio — reverts detectados sem custo de gás
- **Reserva de gás**: mantém ETH mínimo intocável para garantir capacidade de execução (`gasReserveEth` por par)
- **Reserva CEX mínima**: protege saldo mínimo OKX para cobrir variações pós-ordem (`min-cex-usd-reserve`, `min-cex-eth-reserve`)
- **Idempotência CEX via clientOrderId**: UUID gerado antes da ordem — em crash/retry nunca duplica a order na corretora
- **Cooldown entre trades**: intervalo mínimo configurável entre execuções (`cooldown-between-trades-ms`)

### Preflight e Validação de Startup
- **Preflight checks modular**: 6 checks independentes executados antes do loop principal (RPC, wallet, CEX API, price feed, taker fee, viabilidade de trade size)
- **Checks críticos vs warnings**: checks críticos bloqueiam o boot; warnings alertam sem interromper
- **Verificação de taker fee real**: consulta OKX API no startup e exibe a taxa atual
- **Reconciliação de hedge órfão**: ao reiniciar, detecta ordens CEX abertas do ciclo anterior e as resolve antes de operar

### Persistência e Rastreabilidade
- **Histórico de trades em PostgreSQL**: cada execução é gravada assincronamente (fire-and-forget) sem impactar latência do loop
- **Versionamento de schema com Flyway**: migrações versionadas, rollback seguro
- **HedgeJournal em PostgreSQL**: registro durável de ordens CEX pendentes — sobrevive a crashes e reinicializações
- **Tabela de startup runs**: rastreia cada inicialização com resultado dos preflight checks

### Inventário e Rebalanceamento
- **Pool USDC compartilhado (lock-free)**: `SharedUsdcReserve` usa AtomicLong + CAS para arbitrar USDC entre engines concorrentes sem locks
- **Rebalanceamento automático CEX**: verifica periodicamente (padrão: 5 min) se o portfólio está desequilibrado e corrige via ordem de mercado na CEX
- **Target allocation configurável**: define a % alvo ETH/USDC (`inventory.rebalance.target-eth-pct`)
- **Floor dinâmico por trade**: calcula spread mínimo necessário considerando gas real, pool fee do par e taker fee OKX em tempo real

### Monitoramento
- **Notificações Telegram**: alerta em cada trade executado com lucro, spread capturado, hash da tx e patrimônio atualizado
- **Heartbeat diagnóstico**: emite métricas periódicas de equity e latência (configurável, desligado por padrão)
- **Structured logging**: eventos em JSON — `TRADE_DISPATCHING`, `TRADE_REVERT`, `HEDGE_SUCCESS` — para ingestão em log aggregators

### Configuração e Operação
- **Perfis de estratégia**: `CONSERVATIVE` / `MODERATE` / `AGGRESSIVE` — ajustam trade size, lucro mínimo e slippage tolerance
- **Taker fee dinâmica**: `CexFeeProvider` busca fee real da OKX com cache de 1h — elimina configuração manual
- **Toggle por par**: cada par tem `enabled: true/false` independente com zero overhead quando desativado
- **Trade size fixo ou proporcional**: cada par pode ter tamanho fixo em USD (`trade-size-usd`) ou proporcional ao saldo disponível

## Arquitetura

| Módulo | Responsabilidade |
|---|---|
| `arb-domain` | Modelos de domínio puros (DDD): `Trade`, `HedgeEntry`, `PairConfig`, `TradeDirection`, interfaces de repositório |
| `arb-cex` | Cliente OKX: `OkxTradeClient`, `CexFeeProvider`, `CexInventoryService` |
| `arb-core` | Serviços de infraestrutura: execução DEX/CEX, inventário, rebalanceamento, preflight checks |
| `arb-engine` | Engine de arbitragem multi-par (`ArbEngine`) — instanciado por par via `PairEngineConfig` |
| `arb-persistence` | PostgreSQL + Flyway: adaptadores JPA para `TradeRepository` e `HedgeRepository` |
| `arb-monitor` | Feeds de preço: WebSocket OKX (`OkxPriceFeed`), eventos DEX (`UniswapDexPriceFeed`) |
| `arb-app` | Bootstrap Spring Boot, `PairEngineConfig`, `TelegramService` |

## Configuração Rápida

### Variáveis de Ambiente (`.env`)

```env
BASE_RPC_URL=https://mainnet.base.org
WALLET_PK=0x...sua_chave_privada...
OKX_API_KEY=...
OKX_SECRET_KEY=...
OKX_PASSPHRASE=...
TELEGRAM_BOT_TOKEN=...   # opcional
TELEGRAM_CHAT_ID=...     # opcional
DB_URL=jdbc:postgresql://localhost:5432/arbbot
DB_USER=arbbot
DB_PASSWORD=...
```

### Adicionar Novo Par (application.yml)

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
        cex-trading-product-id:    "MEUTOKEN-USDC"
        cex-price-feed-product-id: "MEUTOKEN-USDC"
        gas-reserve-eth:       0.010
        min-quote-to-buy:      20.00
        min-cex-quote-reserve: 20.00
        min-cex-base-reserve:  0
        tick-interval-ms:      2000
        min-net-profit-usd:    0.10
```

### Build e Execução

```bash
./gradlew clean build -x test
./gradlew :arb-app:bootRun
```
