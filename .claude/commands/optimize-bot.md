Você está trabalhando no repositório `uniswap-arbitrage-bot`, um bot de arbitragem **hedge delta-neutro** que opera entre a DEX Uniswap V4 (Base mainnet) e a CEX OKX. Estrutura multi-módulo Kotlin/Spring Boot.

## Módulos relevantes

| Módulo | Responsabilidade |
|--------|-----------------|
| `arb-app` | Spring Boot entry point, `TelegramService`, `PairEngineConfig` |
| `arb-core` | `TelegramNotifier` (interface), `BlockchainConfig`, `PairInventoryService` |
| `arb-engine` | `ArbEngine` — loop principal de arbitragem |
| `arb-monitor` | `UniswapDexPriceFeed` (WebSocket V4), `OkxPriceFeed` |
| `arb-cex` | `CexInventoryService`, `CexFeeProvider`, `OkxTradeClient` |

---

## Melhorias já implementadas — NÃO refazer

Os commits abaixo já estão no histórico (`git log --oneline`):

```
e0080b5  fix(engine): torna SKIP[FLOOR] visível e corrige staleness check no DEX feed
d01e95f  feat(telegram): exibe breakdown DEX/CEX e variação de patrimônio pós-trade
f3fe88b  refactor(telegram): otimiza templates de mensagem por tipo de evento
```

**Resumo do que foi feito:**
- `TelegramService` agora tem 3 templates distintos: `buildSuccessMessage`, `buildRebalanceMessage`, `buildAlertMessage`
- Mensagens de sucesso exibem `💎 DEX / 🏦 CEX / 💰 Total` com variação `(+$X vs ant. $Y)`
- `TelegramNotifier` recebe `dexUsd` e `cexUsd` como parâmetros opcionais (default `ZERO`)
- `ArbEngine.logSkipFloor()` loga `SKIP[FLOOR][par] spread=X% floor=Y% gap=Z%` a cada 5s
- `UniswapDexPriceFeed.latestPriceFor()` retorna `null` quando o pool está stale (>30s sem swap), forçando fallback RPC

---

## Tarefa: corrigir inicialização dupla do WebSocket DEX

### Problema observado nos logs de startup

```
[DEX-FEED] Conectando ao WebSocket: wss://...
[DEX-FEED] PoolManager=... | pools=[0x96d4...]          ← 1 pool (ETH/USDC original)
[DEX-FEED] Conectado — assinando 1 pool(s): [0x96d4...]
[DEX-FEED] WebSocket fechando [1000 Normal Closure]     ← fecha imediatamente!
...
[DEX-FEED] Conectando ao WebSocket: wss://...
[DEX-FEED] PoolManager=... | pools=[0x96d4..., 0xc13f..., 0xe870..., 0x7f2a...]  ← 4 pools
[DEX-FEED] Conectado — assinando 4 pool(s): [...]       ← conexão final usada
```

Além disso, ETH/USDC é registrado como **alt pair** com um pool ID diferente (`0xe87077...`):
```
[DEX-FEED] Par alt registrado: ETH/USDC → poolId=0xe87077...
```

### Causa raiz

1. `BlockchainConfig` cria o bean `UniswapDexPriceFeed` e chama `connect()` imediatamente — nesse momento só o pool ETH/USDC original (`0x96d4...`, do `currentEthPoolIdHex`) está configurado.
2. Depois, `PairEngineConfig` registra ETH/USDC, LINK/USDC e UNI/USDC como **alt pairs** via `registerAltPair()` e chama `reconnect()` — aí abre nova conexão com 4 pools.
3. O método `latestPriceFor(pair)` usa `altPrices[poolIdHex]` — **não usa `latestPrice`** (AtomicReference do pool original). A primeira conexão alimenta apenas `latestPrice`, que nenhum engine lê.

### Arquivos a ler antes de implementar

```
arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/UniswapDexPriceFeed.kt
  → métodos: connect(), reconnect(), registerAltPair(), latestPriceFor(), isStaleFor()
  → campos: currentEthPoolIdHex, latestPrice, altPrices, pairIdToPoolId

arb-app/src/main/kotlin/com/uniswap/lab/app/config/PairEngineConfig.kt
  → onde registerAltPair() e reconnect() são chamados
  → ordem de inicialização dos beans

arb-core/src/main/kotlin/com/uniswap/lab/core/config/BlockchainConfig.kt
  → onde UniswapDexPriceFeed é criado e connect() é chamado
```

### O que implementar

Avalie qual das duas abordagens é mais limpa dado o código atual:

**Opção A — Adiar o `connect()` inicial**
Remover (ou condicionar) a chamada a `connect()` dentro de `BlockchainConfig`. O primeiro `connect()` real seria disparado pelo `PairEngineConfig` **após** registrar todos os alt pairs, eliminando a reconexão.

**Opção B — ETH/USDC usa `latestPrice` em vez de `altPrices`**
Impedir que `PairEngineConfig` registre ETH/USDC como alt pair. `latestPriceFor()` recairia no path original que lê `latestPrice` para o par ETH/USDC. Exige que `latestPriceFor()` faça fallback para `latestPrice` quando `pairIdToPoolId[pair.id]` não existe mas o par é ETH/USDC.

**Critério de escolha:** menor mudança, sem regressão em pools alt (LINK, UNI).

### Resultado esperado após o fix

Startup deve mostrar **uma única** linha de conexão:
```
[DEX-FEED] Conectado — assinando N pool(s): [...]
```
Sem `[DEX-FEED] WebSocket fechando [1000 Normal Closure]` no startup normal.

### Branch e commit

- Desenvolva em `claude/optimize-telegram-messages-VAp4f`
- Leia os 3 arquivos acima antes de propor qualquer mudança
- Commit: `fix(monitor): elimina reconexão WebSocket desnecessária no startup`
- Push ao final: `git push -u origin claude/optimize-telegram-messages-VAp4f`
