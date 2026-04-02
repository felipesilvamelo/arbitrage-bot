# arb-domain

Modelos de domínio puros e interfaces de alto nível. Este módulo não possui dependências externas (como Spring ou Hibernate), garantindo que a lógica de negócio seja portátil e testável.

## Conteúdo Principal

- **`TradeEvent`**: Representa eventos de arbitragem em todo o sistema.
- **`TradeMetrics`**: Métricas de sucesso, lucro e latência para execuções.
- **`TradeContext`**: Contexto acumulado de preços, spreads e custos para um par.
- **`TradeError`**: Tipos de erro estruturados para execução on-chain e CEX.
- **`TradeDirection`**: Enumeração para as direções `DEX_BUY` e `DEX_SELL`.
- **Interfaces de Port**: Definições para adapters de infra (Ex: `CexTradeClient`, `TokenMetadataPort`).

---

## Port DEX — DexSwapPort

`DexSwapPort` é o port hexagonal que define o contrato de execução para qualquer protocolo DEX.
Todos os adapters (`UniswapV4DexAdapter`, `UniswapV3DexAdapter`, futuramente `AerodromeDexAdapter`) implementam esta interface.

```kotlin
interface DexSwapPort {
    val protocol: DexProtocol
    fun executeSwap(pair, direction, amount, dexPrice, slippageOverrideBps?): DexSwapResult
    fun fetchPrice(pair): BigDecimal?
    fun fetchLiquidity(pair): BigInteger?
    fun discoverPool(pair): PoolDiscovery?
    fun fetchAllActivePrices(pair): List<PoolPriceOffer>
    fun checkBalance(pair, direction, amount, dexPrice, ethBalance, ...): Boolean
}
```

### Value objects do port

| Tipo | Campos | Descrição |
|---|---|---|
| `DexSwapResult` | `success`, `txHash?`, `revertReason?`, `gasUsed?`, `actualOutputAmount?` | Resultado de uma execução DEX |
| `PoolDiscovery` | `feeTier`, `tickSpacing`, `price` | Metadados de uma pool descoberta |
| `PoolPriceOffer` | `feeTier`, `tickSpacing`, `price` | Oferta de preço de uma pool no SOR |

### DexProtocol

```kotlin
enum class DexProtocol {
    UNISWAP_V4,   // Protocolo padrão — hook customizado executeArbi()
    UNISWAP_V3,   // SwapRouter02 — ERC-20 only, sem ETH nativo
    // AERODROME   ← próximo: AMM nativo da Base (TVL #1)
}
```

O campo `PairConfig.dexProtocol` (default `UNISWAP_V4`) determina qual adapter é usado para cada par.
Pares existentes sem o campo no banco recebem `DEFAULT 'UNISWAP_V4'` via Flyway migration `V23`.
