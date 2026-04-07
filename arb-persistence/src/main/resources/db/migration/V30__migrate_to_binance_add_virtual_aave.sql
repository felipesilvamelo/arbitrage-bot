-- ──────────────────────────────────────────────────────────────────────────────
-- V30: Migrar todas as exchanges CEX para Binance PERP — adicionar VIRTUAL e AAVE
--
-- Contexto (2026-04):
--   Investigação on-chain confirmou liquidez V3/Base para 4 pares com cobertura
--   Binance Futures. OKX mantém-se ativo apenas como feed de preço (WebSocket
--   público sem API key — OkxPriceFeed @Service). O OkxTradeClient bean ainda é
--   criado (OKX API keys permanecem obrigatórias no startup), mas okx.enabled=false
--   exclui OKX do CexClientRegistry → zero trades via OKX.
--
--   Pares resultantes após esta migration:
--
--   ETH/USDC:
--     - DEX: Uniswap V3 fee=500 (0x05%), pool=0xd0b53...f224, liq=1.34T
--     - NOTA: V3 NÃO suporta ETH nativo. base_address → WETH9 na Base:
--             0x4200000000000000000000000000000000000006
--     - WETH (0x42) < USDC (0x83) → WETH=token0, USDC=token1
--     - CEX: Binance ETHUSDT PERP, stepSize=0.001 → cex_base_decimals=3
--
--   LINK/USDC:
--     - DEX: mantém V3 fee=3000 (pool 0x08C049..., liq=~3.1T)
--     - CEX: OKX removido → Binance LINKUSDT PERP, stepSize=0.01 → cex_base_decimals=2 (inalterado)
--
--   VIRTUAL/USDC (novo):
--     - VIRTUAL: 0x0b3e328455c4059eeb9e3f84b5543f74e24e7e1b, 18 decimals
--     - VIRTUAL (0x0b) < USDC (0x83) → VIRTUAL=token0, USDC=token1
--     - DEX: V3 fee=3000, pool=0x529d2863..., liq=2.97T, preço=~$0.646
--     - CEX: Binance VIRTUALUSDT PERP, stepSize=1 → cex_base_decimals=0
--     - Price feed: OKX VIRTUAL-USDT-SWAP via canal tickers (SWAP suportado)
--
--   AAVE/USDC (novo):
--     - AAVE: 0x63706e401c06ac8513145b7687a14804d17f814b, 18 decimals
--     - AAVE (0x63) < USDC (0x83) → AAVE=token0, USDC=token1
--     - DEX: V3 fee=3000, pool=0xc562998..., liq=2.87T, preço=~$95.27
--     - CEX: Binance AAVEUSDT PERP, stepSize=0.01 → cex_base_decimals=2
--     - Price feed: OKX AAVE-USDT via canal tickers (SPOT)
--
--   AERO/USDC:
--     - Desabilitado. Binance não tem AERO PERP.
--     - Par e par_cex_configs preservados para reativação futura via OKX.
--
-- Rollback:
--   UPDATE pair_configs SET enabled = false WHERE id IN ('ETH/USDC','LINK/USDC','VIRTUAL/USDC','AAVE/USDC');
--   UPDATE pair_configs SET enabled = true  WHERE id = 'AERO/USDC';
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. Desativar AERO/USDC (sem cobertura Binance PERP) ──────────────────────
UPDATE pair_configs SET enabled = false WHERE id = 'AERO/USDC';

-- ── 2. Migrar ETH/USDC: V4 native ETH → V3 WETH9 ────────────────────────────
-- UniswapV3DexAdapter restrição: NÃO suporta address 0x000...0 (ETH nativo).
-- WETH9 na Base: 0x4200000000000000000000000000000000000006
UPDATE pair_configs
SET base_address      = '0x4200000000000000000000000000000000000006',
    dex_protocol      = 'UNISWAP_V3',
    pool_fee          = 500,
    pool_tick_spacing = 10,
    cex_base_decimals = 3,
    enabled           = true
WHERE id = 'ETH/USDC';

-- DELETE defensivo: V16 já inseriu ETH/USDC|BINANCE (PERP, 0.001). Esta migration
-- requer max_funding_rate_pct=0.000500 — apaga e recria para garantir o valor correto.
DELETE FROM pair_cex_configs WHERE pair_id = 'ETH/USDC' AND exchange_id = 'OKX';
DELETE FROM pair_cex_configs WHERE pair_id = 'ETH/USDC' AND exchange_id = 'BINANCE';
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('ETH/USDC', 'BINANCE', 'ETHUSDT', 'PERP', 0.000500);

-- ── 3. Migrar LINK/USDC: OKX → Binance ───────────────────────────────────────
-- cex_base_decimals=2 já correto (stepSize Binance LINKUSDT = 0.01 LINK)
DELETE FROM pair_cex_configs WHERE pair_id = 'LINK/USDC' AND exchange_id = 'OKX';
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('LINK/USDC', 'BINANCE', 'LINKUSDT', 'PERP', 0.000500);

-- ── 4. Novo par: VIRTUAL/USDC ─────────────────────────────────────────────────
INSERT INTO pair_configs (
    id,
    enabled,
    base_symbol,
    base_address,
    base_decimals,
    quote_symbol,
    quote_address,
    quote_decimals,
    pool_fee,
    pool_tick_spacing,
    hooks_address,
    cex_trading_product_id,
    cex_price_feed_product_id,
    cex_base_decimals,
    gas_reserve_eth,
    min_quote_to_buy,
    min_cex_quote_reserve,
    min_cex_base_reserve,
    tick_interval_ms,
    trade_size_usd,
    min_net_profit_usd,
    price_impact_est_pct,
    multi_fee_enabled,
    dex_protocol
) VALUES (
    'VIRTUAL/USDC',
    true,
    'VIRTUAL',
    '0x0b3e328455c4059eeb9e3f84b5543f74e24e7e1b',
    18,
    'USDC',
    '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913',
    6,
    3000,
    60,
    '0x0000000000000000000000000000000000000000',
    'VIRTUALUSDT',         -- coluna legada
    'VIRTUAL-USDT-SWAP',   -- feed via OKX tickers WebSocket (SWAP funciona no canal tickers)
    0,                     -- stepSize Binance VIRTUALUSDT = 1 VIRTUAL
    0.010,
    10.00,                 -- ~15 VIRTUAL mínimo
    20.00,
    0.000000,              -- sem reserva base (PERP-only)
    2000,
    100.00,
    0.05,
    0.0005,
    false,
    'UNISWAP_V3'
);

INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('VIRTUAL/USDC', 'BINANCE', 'VIRTUALUSDT', 'PERP', 0.001000);

-- ── 5. Novo par: AAVE/USDC ────────────────────────────────────────────────────
INSERT INTO pair_configs (
    id,
    enabled,
    base_symbol,
    base_address,
    base_decimals,
    quote_symbol,
    quote_address,
    quote_decimals,
    pool_fee,
    pool_tick_spacing,
    hooks_address,
    cex_trading_product_id,
    cex_price_feed_product_id,
    cex_base_decimals,
    gas_reserve_eth,
    min_quote_to_buy,
    min_cex_quote_reserve,
    min_cex_base_reserve,
    tick_interval_ms,
    trade_size_usd,
    min_net_profit_usd,
    price_impact_est_pct,
    multi_fee_enabled,
    dex_protocol
) VALUES (
    'AAVE/USDC',
    true,
    'AAVE',
    '0x63706e401c06ac8513145b7687a14804d17f814b',
    18,
    'USDC',
    '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913',
    6,
    3000,
    60,
    '0x0000000000000000000000000000000000000000',
    'AAVEUSDT',    -- coluna legada
    'AAVE-USDT',   -- feed via OKX tickers WebSocket (SPOT)
    2,             -- stepSize Binance AAVEUSDT = 0.01 AAVE
    0.010,
    10.00,         -- ~0.105 AAVE mínimo a ~$95
    20.00,
    0.000000,      -- sem reserva base (PERP-only)
    2000,
    100.00,
    0.05,
    0.0005,
    false,
    'UNISWAP_V3'
);

INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('AAVE/USDC', 'BINANCE', 'AAVEUSDT', 'PERP', 0.001000);
