-- ──────────────────────────────────────────────────────────────────────────────
-- Configuração dos pares de arbitragem
--
-- Substitui o bloco arbitrage.multi-pair.pairs do application.yml.
-- Adicionar um par novo = INSERT + restart.
-- Ajustar parâmetro    = UPDATE + restart.
-- Desativar par        = UPDATE pair_configs SET enabled = false WHERE id = '...'; restart.
-- ──────────────────────────────────────────────────────────────────────────────
CREATE TABLE pair_configs (
    id                        VARCHAR(20)    PRIMARY KEY,           -- "ETH/USDC"
    enabled                   BOOLEAN        NOT NULL DEFAULT false,

    -- Base token
    base_symbol               VARCHAR(20)    NOT NULL,
    base_address              VARCHAR(42)    NOT NULL,
    base_decimals             INT            NOT NULL DEFAULT 18,

    -- Quote token (sempre USDC no DEX)
    quote_symbol              VARCHAR(20)    NOT NULL DEFAULT 'USDC',
    quote_address             VARCHAR(42)    NOT NULL,
    quote_decimals            INT            NOT NULL DEFAULT 6,

    -- Uniswap V4 pool
    pool_fee                  INT            NOT NULL,
    pool_tick_spacing         INT            NOT NULL,
    hooks_address             VARCHAR(42)    NOT NULL DEFAULT '0x0000000000000000000000000000000000000000',

    -- CEX (OKX)
    cex_trading_product_id    VARCHAR(20)    NOT NULL,
    cex_price_feed_product_id VARCHAR(20)    NOT NULL,
    cex_base_decimals         INT            NOT NULL DEFAULT 2,

    -- Limites operacionais
    gas_reserve_eth           NUMERIC(18,8)  NOT NULL DEFAULT 0.010,
    min_quote_to_buy          NUMERIC(18,4)  NOT NULL DEFAULT 20.00,
    min_cex_quote_reserve     NUMERIC(18,4)  NOT NULL DEFAULT 20.00,
    min_cex_base_reserve      NUMERIC(18,8)  NOT NULL DEFAULT 0,

    -- Trade
    tick_interval_ms          BIGINT         NOT NULL DEFAULT 2000,
    trade_size_usd            NUMERIC(18,4),                         -- null = tradeSizeFactor × saldo
    min_net_profit_usd        NUMERIC(18,4),                         -- null = usa profile global
    price_impact_est_pct      NUMERIC(10,6)  NOT NULL DEFAULT 0.0005,
    min_profit_cost_ratio     NUMERIC(10,4),                         -- null = desabilitado

    -- Rebalanceamento automático (null = desabilitado)
    rebalance_target_base_pct NUMERIC(5,4),
    rebalance_threshold_pct   NUMERIC(5,4),

    updated_at                TIMESTAMPTZ    NOT NULL DEFAULT now()
);

-- ── Dados migrados do application.yml ─────────────────────────────────────────

-- ETH / USDC
INSERT INTO pair_configs (
    id, enabled,
    base_symbol, base_address, base_decimals,
    quote_symbol, quote_address, quote_decimals,
    pool_fee, pool_tick_spacing, hooks_address,
    cex_trading_product_id, cex_price_feed_product_id, cex_base_decimals,
    gas_reserve_eth, min_quote_to_buy, min_cex_quote_reserve, min_cex_base_reserve,
    tick_interval_ms, trade_size_usd, min_net_profit_usd, price_impact_est_pct
) VALUES (
    'ETH/USDC', true,
    'ETH', '0x0000000000000000000000000000000000000000', 18,
    'USDC', '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913', 6,
    100, 1, '0x0000000000000000000000000000000000000000',
    'ETH-USDT', 'ETH-USDT', 4,
    0.010, 20.00, 20.00, 0.005,
    500, NULL, 0.25, 0.0005
);

-- LINK / USDC
INSERT INTO pair_configs (
    id, enabled,
    base_symbol, base_address, base_decimals,
    quote_symbol, quote_address, quote_decimals,
    pool_fee, pool_tick_spacing, hooks_address,
    cex_trading_product_id, cex_price_feed_product_id, cex_base_decimals,
    gas_reserve_eth, min_quote_to_buy, min_cex_quote_reserve, min_cex_base_reserve,
    tick_interval_ms, trade_size_usd, min_net_profit_usd, price_impact_est_pct
) VALUES (
    'LINK/USDC', true,
    'LINK', '0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196', 18,
    'USDC', '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913', 6,
    100, 1, '0x0000000000000000000000000000000000000000',
    'LINK-USDT', 'LINK-USDT', 2,
    0.010, 20.00, 20.00, 0,
    2000, 100.00, 0.05, 0.0005
);

-- UNI / USDC
INSERT INTO pair_configs (
    id, enabled,
    base_symbol, base_address, base_decimals,
    quote_symbol, quote_address, quote_decimals,
    pool_fee, pool_tick_spacing, hooks_address,
    cex_trading_product_id, cex_price_feed_product_id, cex_base_decimals,
    gas_reserve_eth, min_quote_to_buy, min_cex_quote_reserve, min_cex_base_reserve,
    tick_interval_ms, trade_size_usd, min_net_profit_usd, price_impact_est_pct
) VALUES (
    'UNI/USDC', true,
    'UNI', '0xc3de830ea07524a0761646a6a4e4be0e114a3c83', 18,
    'USDC', '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913', 6,
    100, 1, '0x0000000000000000000000000000000000000000',
    'UNI-USDT', 'UNI-USDT', 2,
    0.010, 20.00, 20.00, 0,
    2000, 50.00, 0.05, 0.0005
);
