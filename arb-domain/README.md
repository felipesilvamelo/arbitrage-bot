# arb-domain

Modelos de domínio puros e interfaces de alto nível. Este módulo não possui dependências externas (como Spring ou Hibernate), garantindo que a lógica de negócio seja portátil e testável.

## Conteúdo Principal

- **`TradeEvent`**: Representa eventos de arbitragem em todo o sistema.
- **`TradeMetrics`**: Métricas de sucesso, lucro e latência para execuções.
- **`TradeContext`**: Contexto acumulado de preços, spreads e custos para um par.
- **`TradeError`**: Tipos de erro estruturados para execução on-chain e CEX.
- **`TradeDirection`**: Enumeração para as direções `DEX_BUY` e `DEX_SELL`.
- **Interfaces de Port**: Definições para adapters de infra (Ex: `CexTradeClient`, `TokenMetadataPort`).
