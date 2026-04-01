# Context: Shadow Mode and Pre-Flight Improvements

## Contexto e Objetivo
O objetivo deste refactoring foi melhorar a confiabilidade e auditoria do motor de arbitragem, especificamente no **Shadow Mode** (simulação) e nos **Pre-Flight Checks** (validações de startup).

## O que foi feito (Branch: `feature/shadow-mode-preflight-refactor`)

### 1. Shadow Mode Bypass de Saldo
- **Problema**: O Shadow Mode falhava ao registrar oportunidades ("shadow entries") se o saldo real da conta fosse insuficiente, pois as checagens de saldo ocorriam antes do branch de simulação.
- **Solução**: Reposicionamos o bloco de Shadow Mode no `BaseArbEngine.kt` para ocorrer **antes** das verificações operacionais de saldo (`checkCexBalance`, `checkPairTradeBalance`, `reserveUsdc`).
- **Resultado**: Agora, se o sinal estratégico (spread, floor, limites de posição) for válido, a simulação será registrada independente do capital real disponível.

### 2. Pre-Flight Checks Adaptativos
Transformamos os checks de startup em componentes inteligentes que se adaptam conforme os pares ativos (SPOT vs PERP):
- **`WalletHealthCheck.kt`**: Agora ignora a validação de USDC mínimo na DEX se o bot estiver operando apenas com pares PERP (onde o capital de margem reside na CEX). ETH para gas continua obrigatório.
- **`TradeSizeViabilityCheck.kt`**:
    - Implementado cálculo de custo de gas dinâmico via `GasPriceOracle` (EIP-1559).
    - Ajustado o cálculo de margem mínima: PERP agora exige `2x tradeSizeUsd` como buffer, enquanto SPOT mantém `tradeSize + reserve`.
    - Melhorado o logging para exibir cada par em uma linha dedicada com labels claras (`[PERP]` ou `[SPOT]`).
- **`PriceFeedCheck.kt`**: Estendido para validar o feed de preço de **todos** os pares ativos, não apenas do ETH-USDT.

### 3. Logging Estruturado (Startup)
- **`StartupHealthCheck.kt`**: Reescrito para organizar os checks em seções visuais (Conectividade, Exchange CEX, Carteira DEX, Pares, Reconciliação).
- Adicionado suporte para mensagens multiline (como os detalhes por par da viabilidade), garantindo que o log de startup seja legível e profissional.

## Instruções para Próximos Passos (Claude Code)
1. **Validação de Build**: Execute `./gradlew build` para garantir que as alterações de injeção de dependência (como o `GasPriceOracle` no `TradeSizeViabilityCheck`) estão corretas.
2. **Teste de Execução**: Verifique se o bot inicia corretamente e se o log de startup reflete as novas seções estruturadas.
3. **Simulação Shadow**: Teste o disparador de shadow mode (com `execution_enabled: false` no Config/YAML) em uma conta sem saldo para confirmar o bypass.

## Áreas de Atenção
- O `BaseArbEngine.kt` teve uma reestruturação significativa no método `evaluate()`. Certifique-se de que o fluxo de `freshPriceGuard` e o log `TRADE_DISPATCHING` estão consistentes.
- Verifique se a injeção do `GasPriceOracle` em `TradeSizeViabilityCheck` não causa conflitos de bean circular, embora não deva ocorrer dada a hierarquia atual.
