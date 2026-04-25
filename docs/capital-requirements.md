# Capital Requirements — Arb Engine Delta-Neutro

Última atualização: 2026-04-25
Base de cálculo: análise dos 10 trades shadow concluídos em 2026-04-24 (BINANCE PERP) com configuração atual do banco (V36).

---

## Premissas

- **ETH/USDC**: `trade_size_usd = 2000`, `leverage = 2x` → margem CEX = $1000/trade
- DEX delta-neutral exige inventário do ativo **antes** do swap:
  - `DEX_SELL` precisa de WETH em carteira
  - `DEX_BUY` precisa de USDC em carteira
- `gas_reserve_eth = 0.01 ETH` (floor intocável, ~$23)
- `min_cex_quote_reserve = $20` (buffer mínimo Binance)
- Pico de concorrência observado em 24/04: **3 hedges ETH simultâneos** na janela 10:47–10:51 BRT (NYSE open)

---

## Capital mínimo para reproduzir 24/04

### Lado DEX (Base mainnet)

| Item | Cálculo | Valor |
|---|---|---|
| WETH (3 SELLs simultâneos) | 3 × $2000 | $6.000 |
| USDC (3 BUYs simultâneos) | 3 × $2000 | $6.000 |
| ETH para gas | 0.05 ETH (5× o floor) | ~$115 |
| **Subtotal DEX** | | **~$12.115** |

### Lado CEX (Binance USDT-M Futures)

| Item | Cálculo | Valor |
|---|---|---|
| Margem 3 PERP (2x leverage) | 3 × ($2000 / 2) | $3.000 |
| Reserva mínima configurada | `min_cex_quote_reserve` | $20 |
| Buffer manutenção / PnL não realizado | ~3x safety sobre spread adverso 0.30% × $6k | ~$500 |
| **Subtotal CEX** | | **~$3.520** |

### Total operacional

**~$15.6k** para reproduzir 24/04 com 3 hedges ETH concorrentes.

---

## Cenários

| Cenário | DEX | CEX | Total | Compromisso |
|---|---|---|---|---|
| **Lean** (1 hedge por vez) | $4.1k | $1.5k | **~$5.6k** | Perde ~75% das entradas na janela NYSE open |
| **Observado** (3 simult.) | $12.1k | $3.5k | **~$15.6k** | Captura tudo do 24/04 |
| **Confortável** (4 simult.) | $16.1k | $4.5k | **~$20.6k** | Cobre o pico real do NYSE open com folga |
| **Multi-par** (ETH + LINK + AAVE + VIRTUAL, 3 simult. cada) | ~$39k | ~$6.7k | **~$45.7k** | Todos os 4 pares ativos com pico simultâneo |

---

## Impacto da alavancagem

Sem leverage 2x (referência 1x):
- Margem CEX 3 × $2k = $6k (em vez de $3k)
- Total ~$18.6k vs ~$15.6k com 2x
- **Leverage 2x libera ~$3k de capital, ou ~16% a mais de capital efetivo**

Subir para 3x ou 5x economiza apenas $1–2k extra — ganho marginal pequeno porque o **DEX domina o capital total** ($12k de $15.6k).

---

## Insights operacionais

1. **DEX domina o capital.** A maior parte ($12k de $15.6k) está em WETH+USDC on-chain. Leverage só ataca o lado CEX (~$3k). Subir leverage tem ganho marginal decrescente.

2. **Rebalanceamento WETH↔USDC é o ponto crítico.** Após 3 SELLs sequenciais, WETH zera e USDC dobra. Se o próximo sinal for SELL, o bot fica sem WETH e perde oportunidade. Possíveis estratégias:
   - Alocação WETH-pesada em horários historicamente DEX_SELL (NYSE open 10:30 BRT confirma esse bias).
   - Rebalance via CEX withdraw (lento) ou swap interno em Aerodrome.

3. **Capital multi-par é caro (~$45k).** AAVE/LINK/VIRTUAL não dispararam trades em 24/04, então alocar capital para eles ainda é especulativo. Promover apenas após dados shadow comprovarem PnL > custo de capital por par.

4. **Recomendação para go-live:** começar com **$20k** (cenário "Confortável", só ETH/USDC, 4 hedges). Validar 2–4 semanas. Adicionar pares apenas quando shadow data justificar.

---

## Rebalanceamento de inventário

### Rebalanceamento natural (por round-trip)

Cada hedge é um par de swaps DEX (entry + exit) que se anulam em inventário:

| Hedge | Entry (DEX) | Exit (DEX) | Net inventário |
|---|---|---|---|
| `DEX_SELL` | -WETH, +USDC | +WETH, -USDC (DEX_BUY) | **zero** |
| `DEX_BUY` | +WETH, -USDC | -WETH, +USDC (DEX_SELL) | **zero** |

O `ExitEngineService.closeHedgePosition` confirma esse fechamento on-chain (campo `exitDexTxHash` no resultado). CEX espelha — o perp abre na entry e fecha na exit. Round-trip ideal preserva totalmente o inventário e realiza apenas o PnL do spread.

### Limites do rebalanceamento natural

O round-trip se anula em inventário **apenas no fechamento**. Durante o hold (2h+ típico no NYSE open), o WETH consumido pela entry fica "preso" como exposição CEX long perp. Sinais novos durante esse intervalo exigem **WETH adicional em estoque** — não há reciclagem natural de capital dentro da janela.

Caso real 24/04 — NYSE open:

```
10:47  Entry #2 DEX_SELL  → -0.86 WETH (estoque: -$2k WETH)
10:49  Entry #3 DEX_SELL  → -0.86 WETH (estoque: -$4k WETH)
10:51  Entry #1 DEX_SELL  → -0.86 WETH (estoque: -$6k WETH)
       ─── 2h25m de hold com 3 hedges abertas ───
13:16  Exit #1, #2, #3   → +2.59 WETH (estoque: zero)
```

**O capital DEX ($12k de WETH+USDC) define o paralelismo máximo durante a janela quente — não é capital "ocioso".** Sem ele, oportunidades simultâneas são perdidas.

### Inventory drift (custo do hedge)

Mesmo com round-trip perfeito, há transferência líquida entre WETH e USDC:

1. **Drift de preço:** se ETH sobe X% durante o hold, exit DEX_BUY paga mais USDC para recomprar a mesma quantidade WETH. PnL total é protegido pelo PERP, mas o quote token drena.
   - $2k notional × move 0.5% = ~$10 de drift por hedge
   - 100 hedges = ~$500–1000 de drift acumulado, sempre na direção da tendência

2. **Pool fee on-chain:** 0.05% × $2k × 2 swaps (entry + exit) = $2/hedge, sempre saindo do quote token (USDC).
   - 100 hedges = ~$200 de USDC drenado mesmo sem drift de preço

### Rebalance manual recomendado

Frequência: **semanal** (ou quando WETH ou USDC ficar abaixo de 30% da alocação alvo).

Rotas possíveis:
- Aerodrome V3 WETH↔USDC (mesma chain, baixo custo)
- Withdraw Binance USDT → bridge para Base → swap USDT→USDC
- Withdraw Binance ETH → bridge para Base como WETH

Tracking: ver issue de automação do rebalance semanal.
