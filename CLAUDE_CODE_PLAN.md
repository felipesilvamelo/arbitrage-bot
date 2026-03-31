# Plano de Refatoração: Separação de Lógica PERP e SPOT

## Objetivo Principal
O objetivo desta refatoração é eliminar o alto grau de acoplamento atual entre as lógicas de negociação **SPOT** (à vista, com liquidação física) e **PERP** (contratos perpétuos) no projeto `arb-engine`. Como a estratégia agora foca primordialmente em **Perpétuos**, a lógica de Spot gera dívida técnica desnecessária no "hot-path" principal.

A meta é **remover todas as branches condicionais mistas** (ex: `if (tradeType == CexTradeType.PERP)`) do motor principal e dos serviços adjacentes, criando fluxos de inteligência, custeio e encerramento coesos para cada domínio.

---

## 🔍 Contexto do Acoplamento Atual (Para o Claude Analisar)
- **`ArbEngine.kt` / `evaluate()`**: O motor atual tenta calcular `fundingCostUsd`, monitorar limites de posições abertas (`hedged.openPerpCount() < maxConcurrentPerpPositions`) e conferir depósitos físicos preventivos pre-loaded. Tudo isso roda sequencialmente na mesma avaliação de Oportunidade DEX.
- **`CexInventoryService.kt`**: O método `hasAdequateBalance` contém uma árvore de decisão perigosa e verbosa, que bifurca a verificação física (`DEX_BUY + SPOT` = altcoin) versus a verificação isolada de carteira (`DEX_BUY + PERP` = margem USDT).
- **`ExitEngineService.kt` / `HedgedExecutionService.kt`**: Precisam constantemente deduzir se encerram a operação enviando uma ordem de spot market (para destilar altcoins) ou se abrem ordens opostas com flag `reduceOnly=true` (para fechar o contrato).

## 🛡️ O que NÃO deve ser alterado (Shared Core)
- **Roteador DEX (Uniswap V4)**: A lógica de descoberta de spread via pools com taxas múltiplas e extração do `dexPrice` e simulação local (`PoolStateReader` / `Smart Order Routing`).
- **Oráculo de Custo (EIP-1559)**: A avaliação do custo de gas (`gasCostUsd`) na blockchain da Base continua sendo transversal a ambos modelos.
- **Integração Externa (CexTradeClient)**: A assinatura subjacente da API CEX (Okx, Binance, etc.) permanece, apenas se injetando os parâmetros adequados.

---

## 🛠️ Plano Passo-a-Passo de Implementação (Para o Claude Code)

### Fase 1: Padrão *Template Method* para a Engine
1. Extraia o "hot-path" comum do arquivo `ArbEngine.kt` para uma superclasse base (ex: `AbstractArbEngine` ou `BaseArbEngine`).
   - Mantenha na superclasse abstrações de execução primária, spread calculation, fallback do gas e os circuit breakers globais.
   - Defina escopos abstratos para funções especialistas (ex: `resolveMarginCosts`, `evaluatePositionLimits`, `calculateRequiredLeverageBalance`).
2. Crie o módulo filho puro para derivativos: **`PerpArbEngine`** (herdando da base). 
   - Transfira para ele a conta e penalização do *funding rate*, os limites de posições simultâneas, e o trigger margin mínimo exigido de 2x (cross leverage buffer).
3. Crie o módulo filho **`SpotArbEngine`** (focado apenas em saldo base, inventário de alts).

### Fase 2: Limpeza dos Serviços de Inventário
1. No `CexInventoryService.kt`, repense o acoplamento:
   - Extraia o *tracking global* de funding para ele poder existir isolado na RAM sem interferir no balanço físico.
   - A lógica complexa do método `hasAdequateBalance` deve preferencialmente pertencer às *Engines Reais*, ou um serviço especializado: crie `PerpMarginService` versus `SpotInventoryService`. A verificação de margin da CEX deve considerar nativamente as mecânicas de Short usando USDT.

### Fase 3: Exit e Execution Services Independentes
1. Para o modelo de *Exit* de derivativos, modifique o `HedgedExecutionService` e o `ExitEngine` (construindo ou adaptando para um `PerpExitEngine`).
2. Confirme que TODAS as ordens de devolução ou encerramento do engine Perp emitam obrigatoriamente a flag **`reduceOnly`**. Não devem existir ordens opostas de compensação spot no CEX para este setup.
3. Eventos globais (TradeEvent) e notificações de Telegram precisam ser atualizados para as descrições corretas: "Position Closed/Hedged" em vez de manipulação de altcoins.

### Fase 4: Limpeza do Core e Toggles (Opcional)
1. Como o usuário passará a focar apenas em PERP, o motor de `Spot` poderia ser movido para pacotes assinalados como legado (`com.uniswap.lab.engine.legacy.spot`) ou limpo permanentemente. 
2. As feature flags no ConfigCat (via `TradingModeToggleService`) de `spot_enabled` se tornarão lixo passivo e referências em banco ao table `pair_cex_configs` (coluna `trade_type`) podem ser padronizadas como imutáveis para `PERP`.

## ⚠️ Regras Essenciais e Checklists de Migração
- Avalie se as refatorações impactam os testes de variante de estado: `ArbEngineInvariantTest` e `CexInventoryServiceInvariantTest`. A base de cobertura deve ser atualizada para focar no engine especialista.
- Preserve todas as capturas subjacentes voltadas para shadow pool mode (o `toggleService.isExecutionEnabled`).
- Mantenha a integridade do monitoramento (logs explícitos via `TradeEvent`) sem quebrar a deserialização JSON para painéis agregadores (Elastic/Kibana).
