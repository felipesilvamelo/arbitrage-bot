-- ──────────────────────────────────────────────────────────────────────────────
-- V29: Adicionar par AERO/USDC — Uniswap V3 Base × OKX AERO-USDT-SWAP
--
-- Contexto (2026-04):
--   AERO (Aerodrome Finance) é o token nativo do maior DEX da Base mainnet.
--   Investigação dos pools V3 revelou:
--
--   Pool V3 AERO/USDC (fee=500, tickSpacing=10):
--     - Endereço: 0xe5b5f522e98b5a2baae212d4da66b865b781db97
--     - Liquidez: 456,424,311,143,454,166 (~$145M estimado)
--     - Preço DEX: $0.3188/AERO (slot0 verificado on-chain)
--     - Preço CEX (OKX): $0.3160/AERO — spread ~0.89% ✅
--
--   Pool V3 AERO/USDC (fee=3000, tickSpacing=60):
--     - Endereço: 0x2426dc0a657bd481ab48f86c1616431905901238
--     - Liquidez: 10,696,435,281,636,396 (boa liquidez secundária)
--
--   Descartados (outros fee tiers):
--     - fee=500 escolhido por menor custo (0.05%) e maior liquidez
--
--   Ordenação token vs USDC (address sort):
--     USDC (0x8335...) < AERO (0x9401...) → USDC=token0, AERO=token1
--     → baseIsToken0=false (computado automaticamente pelo PairConfig)
--     → decimalAdjustment = 10^(18-6) = 10^12 (computado automaticamente)
--
--   CEX: OKX AERO-USDT-SWAP (PERP)
--     - ctVal=10 AERO/contrato — OkxTradeClient divide automaticamente por ctVal
--     - lotSz=1 contrato (10 AERO = ~$3.2 mín)
--     - Volume 24h: ~313k contratos = ~$990k
--     - cex_base_decimals=2: precisão do amount AERO antes da divisão por ctVal
--
--   Nota: AERO-USDT spot não existe na OKX — usar AERO-USDT-SWAP como feed de preço.
--   O canal 'tickers' do WebSocket OKX funciona com instrumentos SWAP.
--
-- Para reabilitar fee=3000 como rota secundária (SOR):
--   UPDATE pair_configs SET multi_fee_enabled = TRUE WHERE id = 'AERO/USDC';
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
    multi_fee_enabled,
    dex_protocol
) VALUES (
    'AERO/USDC',
    true,
    'AERO',
    '0x940181a94A35A4569E4529a3CDfB74e38FD98631',
    18,
    'USDC',
    '0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913',
    6,
    500,
    10,
    '0x0000000000000000000000000000000000000000',
    'AERO-USDT-SWAP',   -- coluna legada (V11 migrou para pair_cex_configs)
    'AERO-USDT-SWAP',   -- feed via canal tickers OKX (funciona com SWAP)
    2,                  -- precisão AERO antes da divisão por ctVal=10 no OkxTradeClient
    0.010,
    10.00,              -- ~31 AERO mínimo (valor menor pois AERO é barato)
    20.00,
    0.000000,           -- sem reserva base (PERP-only, capital na CEX)
    2000,
    100.00,
    0.05,
    0.0005,
    false,
    'UNISWAP_V3'
);

-- ── 2. CEX candidato: OKX AERO-USDT-SWAP (PERP) ─────────────────────────────
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('AERO/USDC', 'OKX', 'AERO-USDT-SWAP', 'PERP', 0.001000);
