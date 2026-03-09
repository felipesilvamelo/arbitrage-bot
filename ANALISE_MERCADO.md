# Análise de Mercado — arb-engine

> Documento de referência estratégica e técnica do motor de arbitragem CEX/DEX.
> Reflete o estado atual do bot após migração para OKX e ativação dos pares LINK/USDC e UNI/USDC.

---

## Sumário

1. [Contexto e Posicionamento](#1-contexto-e-posicionamento)
2. [Arquitetura Atual](#2-arquitetura-atual)
3. [Análise do Mercado de Arbitragem CEX/DEX](#3-análise-do-mercado-de-arbitragem-cexdex)
4. [Análise SWOT](#4-análise-swot)
5. [Roadmap Técnico](#5-roadmap-técnico)
6. [Análise de Risco Operacional](#6-análise-de-risco-operacional)
7. [Métricas e Indicadores de Desempenho](#7-métricas-e-indicadores-de-desempenho)
8. [Recomendações Estratégicas](#8-recomendações-estratégicas)

---

## 1. Contexto e Posicionamento

O **arb-engine** é um motor de arbitragem **delta-neutro** que opera capturando discrepâncias de preço entre a Uniswap V4 (DEX, Base mainnet) e a OKX (CEX). Cada oportunidade detectada dispara as duas pernas do hedge de forma simultânea — sem acúmulo direcional de inventário.

### Modelo de negócio

```
cexPrice > dexPrice  →  DEX_BUY  + CEX_SELL  (compra DEX, vende CEX)
dexPrice > cexPrice  →  DEX_SELL + CEX_BUY   (vende DEX, compra CEX)
```

O lucro por ciclo é o spread bruto menos os custos de execução:

```
netProfit = spread × tradeSizeUsd − gasCostUsd − poolFeeUsd − cexFeeUsd
```

O bot executa exclusivamente quando `netProfit > minNetProfitUsd` (configurável por perfil).

### Pares ativos

| Par | Pool fee | CEX | Status |
|---|---|---|---|
| ETH/USDC | 0,05% (fee=500) | OKX `ETH-USDC` | Ativo |
| LINK/USDC | 0,3% (fee=3000) | OKX `LINK-USDC` | Ativo |
| UNI/USDC | 0,01% (fee=100) | OKX `UNI-USDC` | Ativo |

---

## 2. Arquitetura Atual

### 2.1 Stack técnica

| Componente | Tecnologia |
|---|---|
| Linguagem | Kotlin 2.1.20 |
| Framework | Spring Boot 3.4.3 |
| Build | Gradle 9.3.1 (Kotlin DSL, multi-módulo) |
| JVM | Java 21 |
| Blockchain | Web3j 4.10.3 |
| **CEX feed** | **OKX API v5 — WebSocket (OKX + eth_subscribe)** |
| **CEX trading** | **OKX API v5 (HMAC-SHA256, headers OK-ACCESS-\*)** |
| DEX | Uniswap V4 PoolManager — Base mainnet (chain ID 8453) |
| Preço DEX (hot-path) | Cache de eventos `eth_subscribe` Swap — zero eth_call |
| Preço DEX (guard) | `StateView.getSlot0(poolId)` → decodifica `sqrtPriceX96` |
| Smart contract | `ArbitrageRouterV3.sol` (custom) |
| Notificações | Telegram Bot API (async, fail-safe) |
| HTTP | OkHttp 4.12.0 |
| Serialização | Jackson (jackson-module-kotlin) |

### 2.2 Módulos

```
arb-domain
    └── arb-cex          ← CexTradeClient, OkxTradeClient, CexInventoryService
            └── arb-core ← ExecutionService, HedgedExecutionService, InventoryService
                    └── arb-monitor  ← OkxPriceFeed (WebSocket), UniswapDexPriceFeed
                            ├── arb-engine-eth   ← EthArbEngine (ETH/USDC)
                            └── arb-engine-alt   ← ArbEngine (LINK/USDC, UNI/USDC)
                                        └── arb-app
```

| Módulo | Responsabilidade |
|---|---|
| `arb-domain` | Modelos puros: `TradeEvent`, `TradeMetrics`, `TradeDirection`, `PairConfig` |
| `arb-cex` | Clientes CEX: `CexTradeClient` (interface), `OkxTradeClient`, `CexInventoryService` |
| `arb-core` | Infraestrutura: execução on-chain, hedge, inventário, métricas, dashboard, Telegram |
| `arb-monitor` | Feeds: `OkxPriceFeed` (WebSocket CEX), `UniswapDexPriceFeed` (WebSocket DEX) |
| `arb-engine-eth` | `EthArbEngine` — loop event-driven ETH/USDC |
| `arb-engine-alt` | `ArbEngine` — motor genérico parametrizado por `PairConfig` |
| `arb-app` | Entrypoint Spring Boot + `PairEngineConfig` (factory de engines) |

### 2.3 Fluxo de execução

```
[Evento Swap DEX ou tick periódico]
      │
      ├─ OkxPriceFeed.latestPrice()        ← WebSocket OKX (cache atômico)
      ├─ UniswapDexPriceFeed.latestPrice() ← eth_subscribe Swap events (zero eth_call)
      │
      ▼
  TradeDirection.from(cexPrice, dexPrice)
  netProfit = spread × tradeSizeUsd − custos
      │
      ├─ [netProfit < minNetProfitUsd] → descarta
      │
      ▼
  HedgedExecutionService.executeHedgedTrade()
    ├── DEX (background)  → eth_call → sendRaw → polling receipt
    └── CEX (síncrono)    → OKX POST /trade/order (IOC) → polling fill
```

---

## 3. Análise do Mercado de Arbitragem CEX/DEX

### 3.1 Oportunidade

Arbitragem CEX/DEX em L2s (Base, Optimism, Arbitrum) é um segmento de risco assimétrico favorável a bots bem construídos:

- **Gas barato:** Base mainnet custa ~10–100× menos que Ethereum. Uma transação que seria inviável a $5 de gas passa a ser executável a $0,05.
- **Spreads frequentes:** A descentralização dos formadores de mercado DEX (pools AMM) gera desalinhamentos de preço persistentes de 0,1%–0,8% em relação à CEX, especialmente em eventos de alta volatilidade.
- **Execução paralela:** O modelo dual-leg do bot (DEX background + CEX síncrono) reduz a janela de risco para ~100–300 ms.

### 3.2 Competidores

| Tipo | Vantagem | Desvantagem |
|---|---|---|
| Bots MEV (flashbots) | Ordem de execução garantida em blocos | Infraestrutura complexa, alto custo fixo |
| Market makers CEX | Liquidez profunda, latência de co-location | Sem acesso direto a DEX (modelo diferente) |
| Bots de varejo (como este) | Baixo custo de operação, flexível, sem permissão | Sem garantia de ordem de execução no bloco |

O arb-engine compete no nicho de **bots de varejo sem infraestrutura MEV**, onde a vantagem está na velocidade de detecção (WebSocket dual) e na qualidade do filtro de P&L (dynamic floor).

### 3.3 Janelas de spread observadas

Spreads acima do piso dinâmico (~0,33% no perfil AGGRESSIVE) ocorrem com maior frequência:
- No primeiro minuto após anúncios macroeconômicos (Fed, CPI, NFP)
- Nos 5–15 minutos após grandes movimentos em CEXs (liquidações em cadeia)
- Em horários de baixa liquidez DEX (madrugada UTC), quando o pool V4 tem menos rebalanceamento

---

## 4. Análise SWOT

### Forças

- **Delta-neutro por construção:** sem acúmulo direcional de inventário — cada trade é autossuficiente
- **Preço DEX via WebSocket:** latência zero de `eth_call` no hot-path (cache de eventos `eth_subscribe`)
- **Dynamic floor robusto:** incorpora gas, pool fee DEX, taker fee CEX e lucro mínimo no filtro de disparo
- **HedgeJournal:** proteção completa contra crash — reconciliação de posições órfãs no startup
- **Multi-par:** três pares ativos (ETH/USDC, LINK/USDC, UNI/USDC) com USDC compartilhado atomicamente
- **Impacto de preço em tempo real:** lê liquidez ativa (`uint128 L`) via RPC a cada 30 s; fallback conservador por par
- **Auto-rebalance CEX:** corrige drift de portfólio periodicamente sem custo de gás

### Pontos Fracos

- **Sem MEV protection:** transações enviadas via RPC público são visíveis no mempool antes da confirmação — susceptíveis a front-running e sandwich attacks
- **Dependência de um único RPC:** falha do nó BASE_RPC_URL paralisa todos os pares simultaneamente
- **Latência DEX variável:** pools de baixa atividade (LINK, UNI) podem ter segundos sem evento Swap — o fallback para `eth_call` adiciona 200–500 ms de latência extra
- **Sem simulação de impacto multi-tick:** o cálculo de impacto de preço usa reservas virtuais do tick corrente; swaps grandes que cruzam vários ticks terão impacto real maior que o estimado
- **Gestão manual de contratos:** o `ArbitrageRouterV3` não tem upgrade automático — deploys novos exigem re-aprovação de allowances

### Oportunidades

- **Multi-CEX:** Integrar Binance ou Kraken como segundo CEX para redundância e melhor liquidez em caso de interrupção da OKX
- **Novos pares Base:** tokens com alta liquidez na Uniswap V4 Base e produto spot na OKX (ex: VIRTUAL, DEGEN, cbETH)
- **Estratégia de pools de fee baixo:** o par ETH/USDC usa fee=500 (0,05%), mas outros pares podem ter pools ainda mais baratas (fee=100) com boa liquidez
- **Alertas de volatilidade:** engatilhar avaliação imediata quando detectar spike de preço no OkxPriceFeed, sem aguardar o próximo tick regular

### Ameaças

- **OKX pode alterar estrutura de taxas ou endpoints sem aviso prévio** — qualquer mudança na API v5 (rate limits, autenticação, produtos) pode interromper operação
- **Uniswap V4 hooks:** pools com hooks personalizados podem ter comportamento inesperado não coberto pelo router atual
- **Competição crescente:** outros bots de varejo estão operando no mesmo nicho na Base — mais competição comprime spreads capturáveis
- **Mudanças regulatórias:** restrições sobre bots de trading ou arbitragem em jurisdições relevantes
- **Reorganização de bloco (reorg):** raramente, a Base pode sofrer micro-reorgs que invalidam transações já confirmadas — o bot não tem tratamento específico para esse cenário

---

## 5. Roadmap Técnico

### Alta Prioridade

| Item | Descrição | Impacto |
|---|---|---|
| **Flashbots Protect RPC** | Enviar transações DEX via `https://rpc.flashbots.net/fast` em vez de RPC público — elimina exposição ao mempool e risco de sandwich | Alto |
| **Fallback de RPC** | Configurar segundo endpoint RPC (ex: Alchemy + Infura) com failover automático — elimina ponto único de falha | Alto |
| **Métricas por par** | P&L, taxa de sucesso e slippage médio separados por par no dashboard e Telegram | Médio |
| **Alertas de stale feed OKX** | Notificação Telegram quando OkxPriceFeed ficar sem tick por >30 s (atualmente apenas pausa silenciosa) | Médio |

### Média Prioridade

| Item | Descrição | Impacto |
|---|---|---|
| **Simulação multi-tick** | Estimar impacto real de swaps grandes usando `quoter.quoteExactInputSingle()` como alternativa ao cálculo de reservas virtuais | Médio |
| **Modo paper trading** | Flag `dry-run: true` que executa toda a lógica mas não assina transações nem coloca ordens — útil para calibrar perfis sem risco | Médio |
| **Testes de integração** | Cobertura de `HedgedExecutionService`, `OkxTradeClient` e `ArbEngine` com mocks de WebSocket | Médio |
| **Novos pares (VIRTUAL, cbETH)** | Adicionar pares com boa liquidez V4 e produto OKX confirmado | Baixo |

### Baixa Prioridade / Backlog

| Item | Descrição |
|---|---|
| **Dashboard web** | Interface HTTP (Spring MVC ou Ktor) com métricas em tempo real via SSE |
| **Multi-DEX** | Suporte a pools Aerodrome Finance (AMM V2-like) como segunda fonte DEX |
| **Histórico de trades** | Persistência de `TradeEvent` em SQLite para análise retrospectiva de P&L |

---

## 6. Análise de Risco Operacional

### 6.1 Matriz de risco

| Risco | Probabilidade | Impacto | Mitigação atual |
|---|---|---|---|
| Front-running / sandwich | Alta | Médio | Nenhuma — ausência de MEV protection |
| Falha de RPC | Média | Alto | Kill-switch + cooldown automático |
| Split fill (perna CEX não preenchida) | Baixa | Alto | Alerta Telegram HEDGE_SPLIT_FILL |
| Crash com posição CEX aberta | Baixa | Alto | HedgeJournal + reconciliação no startup |
| Stale price feed OKX | Baixa | Médio | Stale guard 30 s — pausa ciclos automaticamente |
| Reorg de bloco | Muito baixa | Alto | Sem mitigação específica |

### 6.2 Cenários de perda

**Cenário 1 — Spread expirou durante execução DEX**
A DEX leg demora >2 s para ser minerada. Nesse intervalo, o preço CEX pode ter se movido contra a posição. O guard de preço fresco (verificação pré-assinatura) reduz esse risco mas não elimina.

**Cenário 2 — Split fill**
DEX confirma mas a ordem IOC na OKX não foi preenchida (liquidez insuficiente, rate limit, timeout). O portfólio fica com exposição direcional até intervenção manual.

**Cenário 3 — Sandwich attack**
Um bot MEV detecta a transação DEX no mempool, insere uma transação antes (sobe o preço) e depois (desce o preço), roubando parte do spread capturado. O `slippage-bps` limita a perda máxima por evento.

### 6.3 Controles existentes

- `slippage-bps: 200` (AGGRESSIVE) — revert automático se slippage exceder 2%
- `GAS_RESERVE_ETH = 0.010` — DEX_SELL bloqueado se saldo ficaria abaixo do mínimo de gás
- `min-cex-usd-reserve: 20.00` / `min-cex-eth-reserve: 0.005` — colchão CEX para variações de fill
- Kill-switch: 5 reverts consecutivos → cooldown de 5 minutos
- `StartupHealthCheck` — valida carteira, allowance, conectividade OKX e taxa de taker antes de iniciar o loop

---

## 7. Métricas e Indicadores de Desempenho

### 7.1 KPIs operacionais

| Métrica | Descrição | Alvo |
|---|---|---|
| Taxa de sucesso | Trades com ambas as pernas preenchidas / total disparado | > 90% |
| Latência DEX | Tempo entre `sendRaw` e recebimento do receipt | < 3 s |
| Latência CEX | Tempo entre `placeMarketOrder` e fill confirmado | < 500 ms |
| Spread médio capturado | Spread bruto médio dos trades executados | > 0,4% |
| P&L líquido diário | Lucro após gas + pool fee + taker fee OKX | > $0 |
| Reverts consecutivos | Contador de reverts — trigger do kill-switch | < 5 |

### 7.2 Custos por trade (referência)

| Custo | Valor típico (Base mainnet) |
|---|---|
| Gas | ~$0,03–$0,08 (200k gas × 0,1 gwei × preço ETH) |
| Pool fee DEX (ETH/USDC, fee=500) | 0,05% × tradeSizeUsd |
| Pool fee DEX (LINK, UNI) | 0,3% / 0,01% × tradeSizeUsd |
| Taker fee OKX | 0,05% × tradeSizeUsd (nível 1 spot) |

### 7.3 Perfis calibrados

| Perfil | Tamanho/trade | Min. lucro | Spread mínimo | Uso recomendado |
|---|---|---|---|---|
| `CONSERVATIVE` | 10% saldo | $0,15 | ~0,70% | Ambiente de teste, capital baixo |
| `MODERATE` | 30% saldo | $0,10 | ~0,47% | Operação balanceada |
| `AGGRESSIVE` | 40% saldo | $0,25 | ~0,42% | Máxima captura, maior exposição |

> `min-net-profit-usd: 0.25` no perfil AGGRESSIVE elimina execuções borderline onde o lucro bruto mal cobre os custos, reduzindo trades de P&L negativo em mercados estressados.

---

## 8. Recomendações Estratégicas

### Curto prazo (próximas 2–4 semanas)

1. **Implementar Flashbots Protect RPC** — a ausência de proteção contra front-running é o maior risco não endereçado. Usar `https://rpc.flashbots.net/fast` como `blockchain.rpc-url` para transações DEX (manter RPC padrão apenas para leitura) elimina exposição ao mempool público sem custo adicional.

2. **Configurar fallback de RPC** — adicionar um segundo `rpc-url-fallback` no `application.yml` com failover automático em `ExecutionService`. Uma única falha de nó não deve paralisar todos os pares.

3. **Adicionar alertas de degradação de feed** — quando `OkxPriceFeed` ficar sem tick por >30 s, enviar notificação Telegram antes de pausar ciclos. Atualmente a pausa é silenciosa.

### Médio prazo (1–3 meses)

4. **Expandir para novos pares de alta liquidez** — avaliar cbETH/USDC e VIRTUAL/USDC na Base. Ambos têm produto spot na OKX e liquidez V4 relevante. Seguir o checklist: confirmar `pool-fee` on-chain, verificar produto CEX, testar com `trade-size-usd` fixo baixo ($20–$30).

5. **Implementar modo paper trading** — flag `dry-run: true` que executa toda a lógica de avaliação e P&L estimado sem assinar transações. Essencial para calibrar `min-net-profit-usd` e `slippage-bps` de novos pares sem risco de capital.

6. **Cobertura de testes** — `OkxTradeClient` e `HedgedExecutionService` sem testes automatizados são os maiores pontos cegos. Adicionar ao menos testes unitários com mock de OkHttp para as rotas críticas (placeMarketOrder, pollOrderFill, reconcileOrphanedEntry).

### Longo prazo (3+ meses)

7. **Multi-CEX para redundância** — integrar Binance Spot como segundo `CexTradeClient` via a interface já existente. Em caso de indisponibilidade da OKX (manutenção, ban de IP, mudança de API), o bot poderia rotear para Binance automaticamente sem interrupção de operação.

8. **Estratégia de liquidez reativa** — monitorar mudanças no `uint128 L` (liquidez ativa) em tempo real e ajustar `trade-size-usd` dinamicamente. Pools com L caindo abaixo de um limiar poderiam ter o tamanho reduzido automaticamente para conter impacto de preço.

---

*Gerado em março de 2026 — estado pós-migração para OKX API v5 e ativação dos pares LINK/USDC e UNI/USDC.*
