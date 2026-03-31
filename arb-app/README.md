# arb-app

Entry point do projeto Uniswap Arbitrage Bot. Este módulo contém a configuração de inicialização (Spring Boot), beans principais e os controladores da API administrativa.

## Onboarding Automático de Pares (API)

O `PairOnboardingController` permite adicionar um novo par ao bot com **um único comando REST**, sem manipulação manual de SQL:

```
POST /api/admin/pairs/onboard?symbol=LINK
```

O endpoint executa automaticamente:
1. **Descoberta de metadados do token**: símbolo, endereço na Base, decimais (via adapter configurável — ex: CoinGecko)
2. **Descoberta de suporte CEX**: verifica quais exchanges cadastradas (OKX, Binance) suportam o par `SYMBOL/USDC`
3. **Criação do `PairConfig`**: persiste na tabela `pair_configs` com `enabled=false` (sempre inativo até revisão manual)
4. **Criação dos `pair_cex_configs`**: registra todas as exchanges que suportam o par

**Resposta de sucesso (HTTP 201):**
```json
{
  "pairId": "LINK/USDC",
  "message": "Par criado com enabled=false. Revise os parâmetros e ative via SQL.",
  "cexCount": 2
}
```

**Erros comuns:**
- `422 Unprocessable Entity` — token ilíquido, não encontrado, ou nenhuma CEX suporta o par
- `409 Conflict` — par já existe no banco

Após o onboarding, revise os parâmetros na tabela `pair_configs` e ative o par:

```sql
UPDATE pair_configs
SET enabled = true, min_net_profit_usd = 0.15, trade_size_usd = 150
WHERE id = 'LINK/USDC';
```

> **Arquitetura**: implementado via Hexagonal Architecture — `OnboardNewPairUseCase` (Application) orquestra três ports: `TokenMetadataPort`, `CexDiscoveryPort` e `PairConfigPersistencePort`. Os adapters de infra ficam em `arb-app`; o domínio é puro e testável sem Spring.

---

## Swagger UI (Admin API)

Interface interativa para os endpoints de administração:

| URL | Conteúdo |
|---|---|
| `GET /swagger-ui.html` | UI Swagger (navegador) |
| `GET /v3/api-docs/admin-api` | OpenAPI 3 spec em JSON |

Endpoints documentados:

| Controller | Endpoints |
|---|---|
| `TradingModeAdminController` | `GET /trading-mode`, `POST /trading-mode/spot`, `POST /trading-mode/perp`, `POST /trading-mode/execution` |
| `PairOnboardingController` | `POST /pairs/onboard?symbol=LINK` |
| `PairSizingController` | endpoints de sizing por par |

Todos sob o prefixo `/api/admin/`.

> O Swagger escaneia exclusivamente o pacote `com.uniswap.lab.app.web.controller` — endpoints internos do Spring (Actuator, etc.) não aparecem no schema.
