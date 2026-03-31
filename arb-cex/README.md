# arb-cex

Interfaces e implementações de clientes para Exchanges Centralizadas (CEX). Suporta atualmente OKX e Binance.

## OKX PERP — Sizing por Contrato (`ctVal`)

Ordens PERP na OKX requerem que o tamanho (`sz`) seja expresso em **contratos**, não em tokens.

- **`contractValueCache`**: cache lazy (`ConcurrentHashMap`) que busca o `ctVal` (valor em token por contrato) via `/api/v5/public/instruments` na primeira ordem de cada instrumento
- **Conversão**: `sz = floor(tokenAmount / ctVal)` — ex: `ctVal=0.01 ETH/contrato` para ETH-USDT-SWAP → 0,5 ETH resulta em `sz=50`
- **`reduceOnly=true`**: todas as ordens de fechamento PERP usam `reduceOnly` — impede abertura de nova posição caso o estado da conta divirja do estado do bot
- **`getTakerFeeRate(instType, instId)`**: fee SWAP obtida separadamente da fee SPOT — evita subestimativa do custo em 50% (SWAP ~0,05% vs SPOT pode diferir)

---

## FundingFeeAccumulatorService

Serviço background que mantém o campo `accumulated_funding_fees` atualizado no `hedge_journal`.

- **`@Scheduled` a cada 30min**: consulta `/api/v5/account/bills?type=8` (funding fees) na OKX
- **Acumulação por posição**: soma as fees pagas desde a abertura de cada hedge e persiste no banco
- **Impacto no Exit Engine**: o `calcExitViability` desconta as funding fees acumuladas do P&L de saída — sem este serviço, o bot calculava P&L incorreto para posições longas abertas
- **Hot-path safe**: corre exclusivamente em background via `@Scheduled`, não bloqueia `ArbEngine` nem `HedgedExecutionService`

---

## Inventário e Rebalanceamento

- **Rebalanceamento automático CEX**: verifica periodicamente (padrão: 5 min) se o portfólio está desequilibrado e corrige via ordem de mercado na CEX (USDT)
- **Target allocation configurável**: define a % alvo ETH/USDT na CEX (`inventory.rebalance.target-eth-pct`)
- **Taker fee dinâmica**: `CexFeeProvider` busca fee real da OKX com cache de 1h — elimina configuração manual
