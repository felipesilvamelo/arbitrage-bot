# Resquícios Arquiteturais ETH — Relatório de Análise

> **Status:** Análise — nenhum fix aplicado
> **Branch:** `claude/analyze-arbitrage-bot-ssqRg`
> **Data:** 2026-03-16

---

## Contexto

O bot nasceu como um motor de arbitragem ETH/USDC puro e foi generificado para suportar pares ERC-20 (LINK/USDC, UNI/USDC) via `PairConfig` + flag `baseIsNativeEth`. Durante essa generificação, diversas suposições ETH-hardcoded sobreviveram no código e causam comportamentos incorretos — ou silenciosamente errados — quando o bot opera pares ERC-20.

Este relatório cataloga todos os achados, classificados por severidade.

---

## CRÍTICO — Bugs que causam cálculos incorretos

### C1 — `gasCostUsd` usa preço do token base em vez de ETH

**Arquivos afetados:**
- `arb-engine/src/main/kotlin/com/uniswap/lab/engine/ArbEngine.kt` — linhas 242-244
- `arb-core/src/main/kotlin/com/uniswap/lab/core/execution/HedgedExecutionService.kt` — linhas 222-224

**Código problemático (idêntico nos dois arquivos):**
```kotlin
val gasCostUsd = BigDecimal(GAS_ESTIMATE.multiply(gasPrice))
    .divide(WEI_PER_ETH, 18, RoundingMode.HALF_UP)
    .multiply(cexMidPrice)   // BUG: cexMidPrice é o preço do token base (LINK, UNI), não ETH
    .setScale(4, RoundingMode.HALF_UP)
```

**Problema:** Gas na Base L2 é pago em ETH. O cálculo correto é:

```
gasCostUsd = (GAS_ESTIMATE × gasPrice / 1e18) × eth_price_usd
```

Ao usar `cexMidPrice` (preço do token base), o cálculo fica:

| Par | `cexMidPrice` | `gasCostUsd` calculado | `gasCostUsd` correto | Erro |
|-----|--------------|----------------------|---------------------|------|
| ETH/USDC | ~$2000 | ~$0.20 | ~$0.20 | ✅ correto |
| LINK/USDC | ~$10 | ~$0.001 | ~$0.20 | ❌ 200× menor |
| UNI/USDC | ~$5 | ~$0.0005 | ~$0.20 | ❌ 400× menor |

**Propagação do erro:**
1. `dynamicFloor` em `ArbEngine.kt:251-252` — spread mínimo calculado incorretamente (aceita trades não lucrativos)
2. `netProfitUsd` em `HedgedExecutionService.kt:229-239` — lucro reportado sistematicamente inflado
3. `PNL_DIVERGENCE` em `ArbEngine.kt:520-553` — comparação entre lucro reportado e `equityDelta` fica distorcida

**Fix necessário:** Substituir `cexMidPrice` por `ethPriceUsd` obtido de `OkxPriceFeed.getLatestPriceFor("ETH-USDT")` — método já existe e funciona corretamente.

---

### C2 — `OkxPriceFeed.onPriceUpdate` só dispara para ETH-USDT

**Arquivo:** `arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/OkxPriceFeed.kt` — linhas 110-113

**Código problemático:**
```kotlin
if (instId == "ETH-USDT") {
    latestPrice.set(price)
    onPriceUpdate?.invoke(price)   // callback nunca invocado para LINK-USDT ou UNI-USDT
}
```

**Problema:** `onPriceUpdate` é o callback que aciona o ciclo de arbitragem em `ArbEngine`. O feed WebSocket da OKX recebe ticks para todos os pares configurados em `DEFAULT_PRODUCTS = listOf("ETH-USDT", "LINK-USDT", "UNI-USDT")`, mas apenas o tick ETH-USDT propaga para a callback.

**Consequência:** Engines para pares LINK/USDC e UNI/USDC nunca recebem um tick de preço e ficam parados indefinidamente. O bot aparenta estar rodando, mas não executa nenhuma arbitragem para pares ERC-20.

**Contexto adicional:** O método `getLatestPriceFor(productId)` já existe e mantém um `Map<String, PriceSnapshot>` corretamente indexado por instrumento. O problema está exclusivamente na lógica do callback.

**Fix necessário:** Tornar `onPriceUpdate` ciente do instrumento — por exemplo, mudar a assinatura para `onPriceUpdate: ((instId: String, price: BigDecimal) -> Unit)?` e invocar para cada instrumento, ou usar um `Map<String, (BigDecimal) -> Unit>`.

---

### C3 — `DiagnosticHeartbeat` requer par ETH nativo para funcionar

**Arquivo:** `arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/DiagnosticHeartbeat.kt` — linhas 60-64, 124-133

**Código problemático — detecção de par ETH:**
```kotlin
val ethPair = pairProps.activePairs().firstOrNull { it.baseIsNativeEth }
    ?: run {
        log.warn("[HEARTBEAT] Par ETH/USDC não encontrado entre os pares ativos")
        return   // heartbeat retorna sem fazer nada
    }
```

**Código problemático — cálculo de equity:**
```kotlin
private fun fetchEquity(cexPrice: BigDecimal): BigDecimal? = try {
    val ethWei  = walletManager.getEthBalanceRaw(walletAddr)
    val ethBal  = BigDecimal(ethWei).divide(WEI_PER_ETH, 6, RoundingMode.HALF_UP)
    val usdcBal = BigDecimal(usdcRaw).divide(USDC_DECIMALS, 2, RoundingMode.HALF_UP)
    ethBal.multiply(cexPrice).add(usdcBal).setScale(2, RoundingMode.HALF_UP)
    // BUG: cexPrice aqui é o preço do token base do par ETH, não necessariamente ETH
```

**Problemas:**
1. Em configurações ERC-20-only (sem ETH/USDC ativo), o heartbeat retorna silenciosamente a cada tick — sem logs de equity, sem alertas de saúde do portfolio
2. `fetchEquity()` lê `ethBalance` (ETH de gas, ~0.01 ETH) e multiplica pelo `cexPrice` do par ETH. Para pares ERC-20 isso calcula o valor da reserva de gas, não do token operacional
3. O portfolio real (LINK ou UNI no DEX + USDC + CEX) não é representado nos snapshots de equity

---

## MÉDIO — Gaps funcionais para pares ERC-20

### M1 — `WalletHealthCheck` verifica ETH mas não USDC operacional

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/startup/checks/WalletHealthCheck.kt` — linhas 33-37

**Código:**
```kotlin
when {
    ethWei == BigInteger.ZERO ->
        CheckResult(name, false, "saldo ETH zero em $address")
    ethBal < minEth ->
        CheckResult(name, true, "$shortAddr | ETH: $ethBal [abaixo da reserva de gas] | USDC: \$$usdcBal")
    else ->
        CheckResult(name, true, "$shortAddr | ETH: $ethBal | USDC: \$$usdcBal")
}
```

**Problema:** O check verifica apenas ETH (correto para gas) mas não emite alerta se USDC for insuficiente para operar. Um deployment com saldo USDC = 0 passaria no health check de startup e tentaria executar trades, falhando silenciosamente.

---

### M2 — `InventorySnapshot.ethBalance` nomeia campo genérico como ETH

**Arquivo:** `arb-core/src/main/kotlin/com/uniswap/lab/core/inventory/PairInventoryService.kt` — linhas 104-108

**Código:**
```kotlin
InventorySnapshot(
    ethBalance  = base,        // recebe saldo LINK, UNI, cbETH — não necessariamente ETH
    usdcBalance = usdc,
    cexPrice    = price ?: BigDecimal.ZERO,
)
```

**Problema:** O campo `ethBalance` na data class `InventorySnapshot` representa "saldo do token base do par", não ETH especificamente. Para pares ERC-20, logs e métricas que exibem `snapshot.ethBalance` mostram "ETH: 150.0" quando na verdade é "LINK: 150.0" — confundindo operadores e dificultando debugging.

---

### M3 — `getLatestPrice()` retorna sempre preço ETH, sem parâmetro de instrumento

**Arquivo:** `arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/OkxPriceFeed.kt` — linhas 140-145

**Código:**
```kotlin
fun getLatestPrice(): BigDecimal? {
    val snap = latestPrice.get() ?: return null
    val age = Duration.between(snap.updatedAt, Instant.now())
    if (age > PRICE_STALE_THRESHOLD) return null
    return snap.price   // sempre ETH-USDT, independente do contexto
}
```

**Problema:** `getLatestPrice()` é uma API pública sem parâmetros que sempre retorna o preço ETH-USDT. Qualquer chamada que não usar `getLatestPriceFor(productId)` explicitamente receberá o preço ETH, potencialmente sem perceber o erro.

O método `getLatestPriceFor(productId: String)` correto existe mas não é o default.

---

## BAIXO — Naming e documentação enganosos

### B1 — Config key `min-cex-eth-reserve` mistura CEX com saldo on-chain

**Arquivo:** `arb-app/src/main/resources/application.yml` — linhas 51-58

```yaml
# HEDGE — Limite mínimo de ETH na carteira DEX (on-chain)
hedge:
  min-cex-eth-reserve: 0.005   # ETH mínimo esperado na carteira DEX
```

O nome `min-cex-eth-reserve` implica reserva na CEX, mas o comentário e o uso real indicam reserva na carteira DEX (on-chain) para gas. Tecnicamente funciona, mas confunde maintainers sobre onde o ETH deve estar.

---

### B2 — Comentário "ETH" em constante de gas em `ExecutionService.kt`

```kotlin
val MIN_GAS_RESERVE = BigDecimal("0.01")   // 0.01 ETH — trava absoluta
```

Correto semanticamente (é de fato 0.01 ETH de gas), mas poderia sugerir que a constante precisa ser parametrizada por token base, o que não é o caso.

---

## Diagrama de causa raiz

```
OkxPriceFeed
├── latestPrice: AtomicRef<PriceSnapshot>  ← sempre ETH-USDT [M3]
├── onPriceUpdate: ((BigDecimal)->Unit)?   ← só invocado para ETH [C2]
│       └─► ArbEngine ERC-20 nunca recebe tick → stuck
└── getLatestPrice(): BigDecimal?          ← sempre ETH price [M3]
        └─► gasCostUsd = gas_wei/1e18 × LINK_price [C1]
                ├─► dynamicFloor subestimado
                ├─► netProfitUsd inflado
                └─► PNL_DIVERGENCE check distorcido

DiagnosticHeartbeat
├── firstOrNull { it.baseIsNativeEth }     ← falha sem ETH pair [C3]
│       └─► return early → sem monitoring
└── fetchEquity()
        └─► getEthBalanceRaw() × cexPrice  ← calcula gas reserve, não portfolio [C3]
```

---

## Tabela de prioridades para fix

| ID | Severidade | Componente | Arquivo | Linhas | Impacto operacional |
|----|-----------|-----------|---------|--------|---------------------|
| C1 | **CRÍTICO** | ArbEngine, HedgedExecutionService | `ArbEngine.kt`, `HedgedExecutionService.kt` | 242-244, 222-224 | P&L e spread mínimo incorretos — erro de até 400× no custo de gas |
| C2 | **CRÍTICO** | OkxPriceFeed | `OkxPriceFeed.kt` | 110-113 | Engines ERC-20 nunca executam — stuck indefinidamente |
| C3 | **CRÍTICO** | DiagnosticHeartbeat | `DiagnosticHeartbeat.kt` | 60-64, 124-133 | Monitoramento de equity para completamente em configs ERC-20-only |
| M1 | **MÉDIO** | WalletHealthCheck | `WalletHealthCheck.kt` | 33-37 | Startup não detecta USDC insuficiente |
| M2 | **MÉDIO** | PairInventoryService | `PairInventoryService.kt` | 104-108 | Logs e métricas mostram "ETH" para saldo LINK/UNI |
| M3 | **MÉDIO** | OkxPriceFeed | `OkxPriceFeed.kt` | 140-145 | API sem parâmetro sempre retorna ETH price |
| B1 | **BAIXO** | Configuração | `application.yml` | 51-58 | Config key com naming ambíguo |
| B2 | **BAIXO** | ExecutionService | `ExecutionService.kt` | comentários | Comentário ETH em constante de gas |

---

## Ordem de fix sugerida

1. **C2 primeiro** — `OkxPriceFeed.onPriceUpdate` para múltiplos instrumentos. Desbloqueia os engines ERC-20 completamente parados.
2. **C1** — Separar `ethPriceUsd` de `cexMidPrice` para cálculo de gas. Corrige todos os cálculos de P&L downstream.
3. **C3** — Refatorar `DiagnosticHeartbeat` para funcionar sem par ETH obrigatório.
4. **M1, M2, M3** — Melhorias funcionais que não bloqueiam operação mas aumentam observabilidade.
5. **B1, B2** — Renaming de baixo risco e alta clareza.
