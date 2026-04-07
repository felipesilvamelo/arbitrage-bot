# arb-cex

Interfaces e implementações de clientes para Exchanges Centralizadas (CEX). Suporta atualmente OKX e Binance.

## OKX PERP — Sizing por Contrato (`ctVal`)

Ordens PERP na OKX requerem que o tamanho (`sz`) seja expresso em **contratos**, não em tokens.

- **`contractValueCache`**: cache lazy (`ConcurrentHashMap`) que busca o `ctVal` (valor em token por contrato) via `/api/v5/public/instruments` na primeira ordem de cada instrumento
- **Conversão**: `sz = floor(tokenAmount / ctVal)` — ex: `ctVal=0.01 ETH/contrato` para ETH-USDT-SWAP → 0,5 ETH resulta em `sz=50`
- **`reduceOnly=true`**: todas as ordens de fechamento PERP usam `reduceOnly` — impede abertura de nova posição caso o estado da conta divirja do estado do bot
- **`getTakerFeeRate(instType)`**: fee de derivativos (SWAP na OKX, FUTURES na Binance) obtida explicitamente — evita subestimativa do custo (Perps ~0,04% vs Spot 0,1%)

---

## Binance PERP — USDT-Ⓜ Futures

A integração Binance suporta contratos perpétuos via endpoint `fapi.binance.com`.

- **Sizing de precisão nativo**: diferente da OKX, a Binance opera nativamente na casa decimal do token (não por contratos engessados); ex: `stepSize = 0.001 ETH`.
- **Hedge Seamless**: os adapters suportam roteamento concorrente, habilitando a negociação PERP de novos pares (como AAVE/USDC e VIRTUAL/USDC).
- **Proteção CexFeeProvider**: possui um backoff embutido de 60s contra o endpoint `/fapi/v1/commissionRate` quando retornar status 401, evitando hammering nos limites de requisição da corretora.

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
- **Taker fee perp-aware**: `CexFeeProvider` busca fee real de derivativos da OKX/Binance com cache de 1h — elimina configuração manual e garante precisão no P&L.
