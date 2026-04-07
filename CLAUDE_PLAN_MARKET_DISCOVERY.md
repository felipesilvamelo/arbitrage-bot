# Automate Auto-Onboarding & Market Discovery (Bot Caçador)

Este plano documenta o escopo de migração arquitetural para o **Claude Code** executar, criando o serviço "Bot Caçador" que injeta os melhores pares de forma autônoma sem interromper os robôs vivos. É requisitado atenção máxima à separação dos repositórios e eventos.

## Proposed Changes

### 1. arb-cex (Módulo de Integração)
Para coletar alvos, precisamos consumir formadores de mercado na CEX (Top Performers).

- **Modificar CEX Clients Ativos**
  - Adicionar as APIs de Tickers de Mercado (Ex: `/fapi/v1/ticker/24hr` na Binance e `/api/v5/market/tickers?instType=SWAP` na OKX).
  - O sistema deve **respeitar as CEXs ativas no `.yml`**. Se apenas a Binance estiver `enabled: true`, o Caçador baterá **apenas** nela, evitando overhead e consumo de API limit inútil em Exchanges desativadas (já que não haveria como capturar liquidez de uma corretora com execução desligada).
  - Extrair a lista e criar métodos que permitam buscar os *Top N Tokens* ordenados pelo `quoteVolume`, fundindo os resultados se ambas as corretoras estiverem vivas.

### 2. arb-core (Serviços e Domínio)
O sistema agendado do bot.

- **Nova Feature Flag & Props (Toggle)**
  - Nas configurações (`application-arbitrage.yml` / `ArbitrageDefaults.kt`), adicione algo como `arbitrage.auto-discovery.enabled: false`. O serviço só rodará e alocará threads/requisições se estiver `true`, garantindo coexistência pacífica e segura.
  
- **Novo `MarketDiscoveryJob.kt`**
  - Criação de um Daemon Spring `@Scheduled` configurado por padrão par rodar a cada **4 horas**.
  - Este Scheduler deve injetar a nova chamada fundida da Binance/OKX (TOP N Tokens de hype).
  - Consulta a base de dados (`PairConfigProvider`) para pular moedas já presentes. No caso do token ser inédito, repassa o bastão para o funil cross-exchange via `OnboardNewPairUseCase`.
  
- **Expandir `OnboardNewPairUseCase.kt`**
  - Modificar o fluxo deste port (ou criar um equivalente automático) para que a persistência insira os pares de descoberta no banco com flag `enabled = true` em vez de salvá-los suspensos.

### 3. arb-app (Eventos e Hot-Reload)
O motor central do Bot não pode ser forçado a reiniciar ou derrubar Websockets para ler moedas novas do banco.

- **Modificar `PairEngineConfig.kt`**
  - Isolar/Refatorar o bloco que gera o construtor do `PerpArbEngine` em um laço fechado (Ex: `startTrackingForPair(pair: PairConfig)`).
  - Implementar um Listener Spring Boot (`@EventListener`). O banco de dados (ou o `MarketDiscoveryJob`) disparará um Evento quando uma moeda sofrer auto-onboarding com sucesso.
  - O Listener irá chamar `startTrackingForPair`, engatando conexões Websockets novas na `CexClientRegistry` em runtime, entregando aos executores de memória sem afetar pares correntes que não tem relação.

### Detalhamento para Claude:
- O Bot encontra-se hospedado como uma suíte Multi-Module Gradle. Preste atenção aos `build.gradle.kts` e imports entre módulos (`arb-core` tem visão limpa, porém Spring events correm sob a casca da `@Configuration` no modulo `arb-app`).
- Priorize logs assertivos (`[HOT-RELOAD]`) ao iniciar os novos Websockets da BinanceOrderBookFeed para os tokens parciais, sem ferir a listagem de objetos globais `activePairs` caso seja iterada concurrentemente.
