# arb-engine

Motor de execução de arbitragem multi-par. Este módulo contém a lógica central de avaliação de oportunidades, execução de hedges e gerenciamento de posições.

## Fluxo de Execução

O diagrama abaixo mostra o caminho completo de uma oportunidade de arbitragem, desde a detecção até a persistência:

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                         ArbEngine.evaluate()                                │
│                         (tick a cada N ms)                                  │
└────────────────────────────────┬────────────────────────────────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │         Coleta de Preços             │
              │  dexPrice  ← UniswapDexPriceFeed     │
              │  cexPrice  ← OkxPriceFeed            │
              │  (ambos via WebSocket — zero RPC)    │
              └──────────────────┬──────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │       Cálculo de Spread              │
              │  rawSpread = |cex - dex| / dex       │
              │  direction = TradeDirection.from()   │
              └──────────────────┬──────────────────┘
                                 │
              ┌──────────────────▼──────────────────┐
              │        Guards de Viabilidade         │
              │  • spread ≥ dynamicFloor?            │
              │  • saldo ETH > gasReserve?           │
              │  • saldo USDC > minQuoteToBuy?       │
              │  • saldo CEX suficiente?             │
              │  • kill-switch ativo?                │
              └──────────────────┬──────────────────┘
                    falha ↙               ↘ passa
              [descarta tick]    ┌─────────▼──────────────┐
                                 │  Guard de Spread Fresco │
                                 │  Re-lê preços e valida  │
                                 │  (protege stale price)  │
                                 └─────────┬──────────────┘
                                           │
                                 ┌─────────▼──────────────┐
                                 │   TRADE_DISPATCHING     │
                                 │   (log JSON emitido)    │
                                 └─────────┬──────────────┘
                                           │
                               ┌───────────▼─────────────────┐
                               │     Shadow Mode guard        │
                               │  isExecutionEnabled?         │
                               └────────┬──────────┬─────────┘
                           false ↙                 ↘ true
                    [log SHADOW_MODE]   ┌───────────▼──────────┐
                    [counter Prometheus]│ metrics.recordTrade() │
                    [return]            │ lastTradeTime = now   │
                                        └───────────┬──────────┘
                                                    │
                        ┌──────────────────▼──────────────────────┐
                        │        HedgedExecutionService            │
                        │                                          │
                        │  ┌─────────────────┐  ┌──────────────┐  │
                        │  │  Perna DEX      │  │  Perna CEX   │  │
                        │  │  (background)   │  │  (síncrona)  │  │
                        │  │  simulação →    │  │  OKX REST    │  │
                        │  │  assina tx →    │  │  POST /order │  │
                        │  │  eth_sendRaw    │  │  clOrdId     │  │
                        │  └────────┬────────┘  └──────┬───────┘  │
                        │           │    aguarda ambas  │          │
                        │           └─────────┬─────────┘          │
                        └─────────────────────┼────────────────────┘
                                              │
                               ┌──────────────▼──────────────┐
                               │  Resultado do Hedge          │
                               │  • sucesso → netProfitUsd   │
                               │  • falha DEX → reverte CEX  │
                               │  • split fill → alerta TG   │
                               └──────────────┬──────────────┘
                                              │
                         ┌────────────────────▼────────────────────┐
                         │              Pós-Trade                   │
                         │                                          │
                         │  ┌──────────────┐  ┌──────────────────┐ │
                         │  │  PostgreSQL  │  │  Telegram        │ │
                         │  │  TradeRecord │  │  notificação     │ │
                         │  │  (async)     │  │  profit + txHash │ │
                         │  └──────────────┘  └──────────────────┘ │
                         │  ┌──────────────┐                        │
                         │  │  Cooldown    │                        │
                         │  │  (N ms)      │                        │
                         │  └──────────────┘                        │
                         └─────────────────────────────────────────┘
```

---

## Cálculo do dynamicFloor

O `dynamicFloor` é o spread mínimo (em %) necessário para a execução. Recalculado a cada tick com base nos custos reais:

```
dynamicFloor = (gasCostUsd + poolFeeUsd + cexFeeUsd + minNetProfitUsd) / tradeSizeUsd
```

| Componente | Origem |
|---|---|
| `gasCostUsd` | `gasPrice × gasLimit` estimado em USD |
| `poolFeeUsd` | `tradeSizeUsd × poolFeePct` (DEX) |
| `cexFeeUsd` | `tradeSizeUsd × CexTakerFeePct` (CEX) |
| `minNetProfitUsd` | Configurado por par (`min-net-profit-usd`) |

---

## Strict Funding-Aware Entry

A configuração global `arbitrage.defaults.strict-funding-entry: true` blinda o robô contra execuções (DEX/CEX) que acarretem a captura de posições onde a Exchange CEX esteja ativamente **cobrando** taxas de margem (Funding Rate Adverso).

- O `PerpArbEngine` verifica, no Hook de viabilidade (`resolveMarginCosts`), a taxa provida pelo `CexFundingRateService`.
- Se a direção desejada para a CEX (Ex: Long / Shorts) for coincidente com a base pagadora no exato momento, o motor aborta o trade instantaneamente, independentemente se o Spread Matemático parecia cobrir o erro.
- Garante assim que o bot seja sistematicamente construído apenas em setups passivos, na qual a Exchange sempre pague para estar esperando.

---

## Exit Engine (Máquina de Saída)

O Exit Engine monitora posições abertas e as fecha automaticamente quando o spread reverter e o P&L mínimo for atingido.

- **Monitoramento automático**: verifica posições `OPEN` no `hedge_journal` a cada 5s.
- **Viabilidade de saída**: calcula `reverseSpread` usando preços reais DEX/CEX e desconta fundings fees.
- **CAS atômico**: `compareAndSetClosing()` garante idempotência — apenas um worker fecha cada posição.
- **Máquina de estados**: `OPEN → CLOSING → CLOSED`.

---

## Auto-Tuning (Threshold Calibration)

O `ThresholdCalibrationRunner` calibra automaticamente 3 parâmetros críticos no startup:

1. **`selfArbThresholdPct`**: baseado no book da CEX.
2. **`cexBalanceBufferPct`**: baseado no spread natural do livro.
3. **`priceImpactEstPct`**: baseado na liquidez da pool Uniswap V4.

Toggle `arbitrage.auto-tune.overwrite`:
- `false` (padrão): calibra apenas valores `NULL` no banco.
- `true`: força recalibração de tudo.

---

## Kill-Switch Automático

Mecanismo de parada por segurança:
- `arbitrage.max-consecutive-reverts`: desativa o motor após N reverts seguidos on-chain.
- Emite alertas via Telegram e log `KILL_SWITCH_ACTIVATED`.

---

## Skip Logging

Quando ativo (`arbitrage.logging.skip-logs-enabled: true`), o bot emite logs `SKIP[*]` explicando por que um trade não foi executado (ex: `SKIP[FLOOR]`, `SKIP[MARGIN]`, `SKIP[NO_CEX_PRICE]`).
- Inclui rate-limit para evitar spam em logs.
