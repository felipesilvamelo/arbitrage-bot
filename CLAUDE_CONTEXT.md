# Context: Shadow Mode and Pre-Flight Improvements

## Contexto e Objetivo
O objetivo deste refactoring foi melhorar a confiabilidade e auditoria do motor de arbitragem, especificamente no **Shadow Mode** (simulação) e nos **Pre-Flight Checks** (validações de startup).

## Plano de Implementação (v3)

Abaixo está o plano completo que serviu de guia para as alterações:

---

### 1. Shadow Mode — Root Cause

O Shadow Mode é ativado quando `toggleService?.isExecutionEnabled == false`.
O `recordShadowEntry` estava posicionado **depois** de verificações de saldo real, então a shadow entry nunca era criada quando não havia saldo.

**Fix**: Mover o branch shadow para **antes** das três checagens operacionais de saldo (`checkCexBalance`, `checkPairTradeBalance`, `reserveUsdc`).
`evaluatePositionLimits` e `calculateRequiredLeverageBalance` ficam onde estão — validam a lógica estratégica (não de capital) e devem continuar bloqueando shadow.

---

### 2. Preflight Checks — Abordagem adaptativa por par

Um deployment pode ter pares SPOT e PERP ao mesmo tempo. A abordagem correta: **cada check inspeciona os tipos reais dos pares ativos** e adapta seu comportamento e output por par.

Detectar o tipo via:
```kotlin
pair.cexCandidates.any { it.tradeType == CexTradeType.PERP }
pair.cexCandidates.any { it.tradeType == CexTradeType.SPOT }
```

| Check | Problema | Solução |
|---|---|---|
| `WalletHealthCheck` | Verifica `minUsdc` DEX globalmente | Verificar USDC apenas se houver pares SPOT ativos |
| `TradeSizeViabilityCheck` | Gas estático; margem mistura SPOT/PERP | Por par: detectar tipo e exibir lógica adequada (Margem 2x para PERP) |
| `PriceFeedCheck` | Valida apenas `ETH-USDT` hardcoded | Validar feed de cada par ativo |

---

### 3. Logs do Preflight Estruturados

- **Objetivo**: Tornar o output de startup legível e categorizado.
- **Log individual por par**: O `PAIR_VIABILITY` agora emite uma linha por par no log, em vez de um bloco multiline colapsado.
- **Seções**: Conectividade, Exchange CEX, Carteira DEX, Pares, Reconciliação.

---

## O que foi feito (Branch: `feature/shadow-mode-preflight-refactor`)

### 1. BaseArbEngine.kt
- Reposicionamos o bloco de Shadow Mode para ocorrer **antes** das verificações operacionais de saldo.
- Movido o log `TRADE_DISPATCHING` e o `freshPriceGuard` para garantir que a simulação use dados consistentes.

### 2. WalletHealthCheck.kt
- Agora adaptativo: Ignora a validação de USDC mínimo na DEX se o bot estiver operando apenas com pares PERP.

### 3. TradeSizeViabilityCheck.kt
- Implementado cálculo de custo de gas dinâmico via `GasPriceOracle` (EIP-1559).
- Ajustado o cálculo de margem mínima: PERP exige `2x tradeSizeUsd`; SPOT mantém `tradeSize + reserve`.
- Logging por linha dedicada com labels `[PERP]` ou `[SPOT]`.

### 4. PriceFeedCheck.kt
- Valida feed de preço de **todos** os pares ativos.

### 5. StartupHealthCheck.kt
- Organiza os checks em seções visuais e lida com mensagens de múltiplas linhas de forma legível.

## Próximos Passos (Claude Code)
1. **Validação de Build**: Execute `./gradlew build`.
2. **Teste de Execução**: Verifique se o log de startup reflete as novas seções estruturadas.
3. **Simulação Shadow**: Teste `execution_enabled: false` em conta sem saldo.

## Áreas de Atenção
- Verifique a injeção do `GasPriceOracle` em `TradeSizeViabilityCheck`.
- O fluxo de `evaluate()` no `BaseArbEngine.kt` foi alterado; revise a ordem lógica se houver erros de execução.
