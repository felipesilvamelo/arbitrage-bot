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

## Gestão de Posições (Exit Engine)

O processo autônomo de fechamento de operações abertas (seja CEX/DEX Hedge ou SHADOW_MODE) ocorre via `ExitEngineService.kt`.

- **Dinâmicas P&L / Margin:** O Exit Engine tenta liquidar operações primariamente **apenas quando** a meta matemática de lucro mínimo (`minExitProfitUsd`) for alcançada pelo colapso do Spread. Em caso de *Funding Rate* negativo forte atuando (Perp Guard), a posição é cortada em Stop-Loss seguro.
- **Time-Based Timeouts (Toggle):** Pode-se habilitar um "Break-even" via cronômetro configurando no dashboard (`timeBasedTimeoutsEnabled: true`). Por padrão, isto vem desligado. Com isso desligado, a **idade da posição** é 100% irrelevante e o robô jamais estopa uma posição apenas "porque passou tempo demais", maximizando as chances matemáticas do Spread ser pago ou capturar funding fields passivos.

---

## Preflight Checks

O `StartupHealthCheck` executa 6 verificações independentes antes de iniciar o loop de arbitragem.

| Check                    | O que verifica                                                          | Crítico? |
|--------------------------|-------------------------------------------------------------------------|----------|
| **RPC Connectivity**     | Conecta ao endpoint Base e lê o número do bloco atual                  | Sim      |
| **Wallet Balance**       | Confirma que a carteira tem ETH suficiente para ao menos uma execução   | Sim      |
| **CEX API**              | Autentica na OKX e consulta saldo de margem USDT — valida credenciais      | Sim      |
| **Price Feed**           | Aguarda o primeiro tick de preço DEX e CEX — confirma feeds ativos      | Sim      |
| **Taker Fee**            | Busca a taker fee de derivativos (SWAP/FUTURES) real da exchange         | Não      |
| **Trade Size Viability** | Calcula se o trade size gera lucro líquido considerando custos de margem | Não      |

- Checks marcados como **Crítico = Sim** bloqueiam o boot.
- Checks não-críticos geram um **warning** nos logs mas não impedem a operação.

---

## DEX Adapter Registry — Multi-Protocol

O `arb-core` hospeda a camada de adapter DEX responsável por rotear cada par ao protocolo correto.

### Componentes

| Classe | Papel |
|---|---|
| `DexAdapterRegistry` | Registra todos os beans `DexSwapPort` e roteia por `PairConfig.dexProtocol`. Falha rápida se protocolo sem adapter. |
| `UniswapV4DexAdapter` | Thin wrapper sobre `ExecutionService` + `PoolStateReader` — zero mudança de comportamento no protocolo padrão. |
| `UniswapV3DexAdapter` | Adapter completo para SwapRouter02. `exactInputSingle` sem deadline, amountIn positivo, `sqrtPriceLimitX96=0`. |
| `UniswapV3Properties` | `@ConfigurationProperties(prefix="blockchain.uniswap-v3")` — `enabled`, `routerAddress`, `factoryAddress`. |

### Habilitando o Uniswap V3

```yaml
# application-arbitrage.yml (ou variável de ambiente)
blockchain:
  uniswap-v3:
    enabled:         ${UNISWAP_V3_ENABLED:false}
    router-address:  "0x2626664c2603336E57B271c5C0b26F421741e481"
    factory-address: "0x33128a8fC17869897dcE68Ed026d694621f6FDfD"
```

O bean `UniswapV3DexAdapter` é criado apenas quando `enabled=true` (`@ConditionalOnProperty`).
Se algum par usar `dex_protocol='UNISWAP_V3'` e o adapter estiver desativado, o boot falha com:

```
IllegalStateException: Protocolo DEX 'UNISWAP_V3' não possui adapter registrado para o par 'LINK/USDC'.
Para UNISWAP_V3: defina blockchain.uniswap-v3.enabled=true no application.yml.
```

### Diferenças críticas V3 × V4

| Aspecto | V4 | V3 |
|---|---|---|
| Contrato | Hook customizado `executeArbi()` | SwapRouter02 `exactInputSingle` |
| Sinal do amount | `amountSpecified` **NEGATIVO** (exactIn) | `amountIn` **POSITIVO** |
| Precificação | `StateView.slot0()` centralizado | `slot0()` direto no contrato da pool |
| Pool discovery | Hook registrado | `factory.getPool(tokenA, tokenB, fee)` |
| ABI selector | customizado | `0x04e45aaf` |
| ETH nativo | Suportado | **Rejeitado** — retorna `DexSwapResult(success=false)` |
| `deadline` | N/A | Ausente no SwapRouter02 (removido vs. SwapRouter original) |

### Extensibilidade

Para adicionar Aerodrome ou qualquer outro protocolo:
1. Criar `AerodromeDexAdapter : DexSwapPort` com `override val protocol = DexProtocol.AERODROME`
2. Adicionar `AERODROME` ao enum `DexProtocol`
3. Registrar o bean com `@ConditionalOnProperty("blockchain.aerodrome.enabled", ...)`

O `DexAdapterRegistry` descobre o novo bean automaticamente. `HedgedExecutionService`, `BaseArbEngine` e todos os engines permanecem inalterados.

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
