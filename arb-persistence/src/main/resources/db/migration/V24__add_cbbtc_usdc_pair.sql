-- ──────────────────────────────────────────────────────────────────────────────
-- V24: Adicionar par cbBTC/USDC — Uniswap V4 Base × OKX BTC-USDT-SWAP
--
-- Contexto (2026-04):
--   cbBTC (Coinbase Bitcoin) é o único par com liquidez real no Uniswap V4
--   na Base mainnet entre ativos estabelecidos.
--
--   Pool V4 cbBTC/USDC (fee=500, tickSpacing=10):
--     - Liquidez: ~$3.17M USD
--     - Volume 24h: ~$986K USD
--     - PoolId: 0x12d76c5c8ec8edffd3c143995b0aa43fe44a6d71eb9113796272909e54b8e078
--
--   Parâmetros dos tokens:
--     - cbBTC: 0xcbB7C0000aB88B473b1f5aFd9ef808440eed33Bf | decimals=8
--     - USDC:  0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913 | decimals=6
--
--   Ordenação V4 (address sort ascendente):
--     USDC (0x833...) < cbBTC (0xcbB...) → USDC=currency0, cbBTC=currency1
--     → baseIsToken0=false (computado automaticamente pelo PairConfig)
--     → decimalAdjustment = 10^(8-6) = 100 (computado automaticamente)
--
--   CEX: OKX BTC-USDT-SWAP (PERP, cross margin)
--     - cex_base_decimals=6 conforme base_increment do produto OKX
--       (referência: KDoc PairConfig.cexBaseDecimals, "cbBTC = 6")
--
--   Operação inicial conservadora:
--     - trade_size_usd=$100 fixo (≈0.0012 BTC @ $84K) — baixo impacto de preço
--     - min_net_profit_usd=$0.10 — threshold mais alto que altcoins
--     - multi_fee_enabled=false — usar apenas fee=500 (pool com liquidez confirmada)
--       Evita SOR selecionar pool mispriced como ocorreu com LINK/USDC (V22).
--
-- Para habilitar multi-fee SOR após validação:
--   Verificar todos os fee tiers V4 cbBTC/USDC on-chain via validateActivePairPools.
--   Se todos estiverem dentro de 1% do CEX:
--   UPDATE pair_configs SET multi_fee_enabled = TRUE WHERE id = 'CBBTC/USDC';
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. Par principal ──────────────────────────────────────────────────────────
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
    multi_fee_enabled
) VALUES (
    'CBBTC/USDC',
    true,
    'cbBTC',
    '0xcbB7C0000aB88B473b1f5aFd9ef808440eed33Bf',
    8,
    'USDC',
    '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913',
    6,
    500,
    10,
    '0x0000000000000000000000000000000000000000',
    'BTC-USDT-SWAP',   -- coluna legada (V11 migrou para pair_cex_configs)
    'BTC-USDT',
    6,
    0.010,
    20.00,
    20.00,
    0.00100000,        -- reserva mínima: 0.001 cbBTC (~$84 @ $84K)
    2000,
    100.00,
    0.10,
    0.0005,
    false
);

-- ── 2. CEX candidato: OKX BTC-USDT-SWAP (PERP) ───────────────────────────────
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('CBBTC/USDC', 'OKX', 'BTC-USDT-SWAP', 'PERP', 0.001000);
