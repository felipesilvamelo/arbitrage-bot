# arb-persistence

Módulo de persistência e repositórios do projeto. Utiliza PostgreSQL e Flyway para gerenciamento de banco de dados.

## Persistência e Rastreabilidade

- **Histórico de trades**: gravações assíncronas no PostgreSQL para não impactar a latência do loop.
- **HedgeJournal**: persistência durável de ordens CEX pendentes para recuperação após crashes.
- **Snapshots de equity**: registra o patrimônio total (DEX + CEX) a cada restart na tabela `equity_snapshots`.
- **Versionamento de schema**: migrações automáticas via Flyway (`db/migration/V*`).

---

## Gerenciar Pares (PostgreSQL)

Os pares de arbitragem são configurados dinamicamente no banco:
- `pair_configs`: tokens, endereços, fees e thresholds.
- `pair_cex_configs`: exchanges candidatas para cada par.

### Adicionar Novo Par

```sql
INSERT INTO pair_configs (
    id, enabled,
    base_symbol, base_address, base_decimals,
    quote_symbol, quote_address, quote_decimals,
    pool_fee, pool_tick_spacing, hooks_address,
    cex_trading_product_id, cex_price_feed_product_id, cex_base_decimals,
    gas_reserve_eth, min_quote_to_buy, min_cex_quote_reserve, min_cex_base_reserve,
    tick_interval_ms, trade_size_usd, min_net_profit_usd
) VALUES (
    'MEUTOKEN/USDC', true,
    'MEUTOKEN', '0x...', 18,
    'USDC', '0x...', 6,
    500, 10, '0x0000..',
    'MEUTOKEN-USDT', 'MEUTOKEN-USDT', 2,
    0.010, 20.00, 20.00, 0,
    2000, 100.00, 0.10
);
```

### Configurar Exchanges Candidatas

```sql
-- OKX
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
VALUES ('MEUTOKEN/USDC', 'OKX', 'MEUTOKEN-USDT');

-- Binance
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
VALUES ('MEUTOKEN/USDC', 'BINANCE', 'MEUTOKENUSDT');
```

---

## Reconciliação de Hedges Órfãos

Ao reiniciar, o bot consulta o PostgreSQL em busca de hedges marcados como `OPEN` ou `CLOSING`.
Hedges que ficaram pendentes (perna CEX aberta sem confirmação DEX) são resolvidos — cancelamento ou compensação — antes do loop de arbitragem começar.
