# arb-core

Módulo de infraestrutura e componentes compartilhados do bot. Gerencia transações on-chain, feature flags, telemetria e o ciclo de vida dos serviços principais.

## Feature Flags Dinâmicas (Kill-Switch SPOT/PERP + Shadow Mode)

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

---

## Shadow Mode (Dry-Run / Apenas Monitoramento)

O Shadow Mode permite validar a estratégia em produção **sem arriscar capital real**. O motor executa integralmente mas intercepta a execução antes de despachar qualquer ordem.

**Comportamento quando `executionEnabled = false`:**

1. Todo o pipeline de avaliação roda normalmente
2. O log `TRADE_DISPATCHING` é emitido (mostra exatamente o que seria despachado)
3. O guard `[SHADOW_MODE]` intercepta antes de chamar `hedged.executePairHedgedTrade()`
4. Um log INFO é emitido com par, direção, spread e lucro líquido que **teria** sido capturado
5. O contador Prometheus `arb.shadow.opportunity.total{pair="..."}` é incrementado
6. `return` — nenhuma ordem é enviada à CEX ou blockchain

---

## Preflight Checks

O `StartupHealthCheck` executa 6 verificações independentes antes de iniciar o loop de arbitragem.

| Check                    | O que verifica                                                          | Crítico? |
|--------------------------|-------------------------------------------------------------------------|----------|
| **RPC Connectivity**     | Conecta ao endpoint Base e lê o número do bloco atual                  | Sim      |
| **Wallet Balance**       | Confirma que a carteira tem ETH suficiente para ao menos uma execução   | Sim      |
| **CEX API**              | Autentica na OKX e consulta saldos ETH e USDT — valida key, secret e passphrase | Sim      |
| **Price Feed**           | Aguarda o primeiro tick de preço DEX e CEX — confirma feeds ativos      | Sim      |
| **Taker Fee**            | Busca a taker fee real da OKX e compara com configs                     | Não      |
| **Trade Size Viability** | Calcula se o trade size configurado gera lucro líquido positivo         | Não      |

- Checks marcados como **Crítico = Sim** bloqueiam o boot.
- Checks não-críticos geram um **warning** nos logs mas não impedem a operação.

---

## Gestão de Gas e Nonce (EIP-1559)

A execução on-chain utiliza infraestrutura dedicada para gas e nonce, evitando overpayment e race conditions.

- **`GasPriceOracle`**: calcula `maxFeePerGas = baseFee × 2 + priorityFee` com teto de 10 gwei.
- **`NonceManager`**: gerencia nonce atômico via `ReentrantLock` — elimina race condition onde duas threads obtinham o mesmo nonce simultaneamente.
- **Re-sincronização automática**: se uma tx for rejeitada por nonce inválido, o `NonceManager` re-sincroniza com a chain.

---

## Observabilidade (Prometheus + Grafana)

O bot exporta métricas reais via **Micrometer + Actuator** no endpoint `/actuator/prometheus`.

| Métrica | Tipo | Tags | Descrição |
|---|---|---|---|
| `arb.trade.latency` | Timer | `pair`, `type` | Latência ponta-a-ponta por par e tipo de trade |
| `arb.trade.success.total` | Counter | `pair`, `type` | Trades executados com sucesso |
| `arb.trade.revert.total` | Counter | `pair`, `reason`, `type` | Falhas/reverts por motivo |
| `arb.session.pnl.usd` | Gauge | — | P&L líquido acumulado da sessão em USD |
| `arb.shadow.opportunity.total` | Counter | `pair` | Oportunidades bloqueadas pelo Shadow Mode |
