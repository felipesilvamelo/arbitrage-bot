-- ──────────────────────────────────────────────────────────────────────────────
-- V32: Ativar cbBTC/USDC (Uniswap V3 × Binance BTCUSDT PERP) + otimizar ETH/USDC
--
-- Contexto (2026-04):
--   cbBTC/USDC foi desabilitado na V28 junto com todos os pares UNISWAP_V4
--   durante testes do adapter V3. O pool fee=100/tickSpacing=1 é o pool com
--   liquidez real (confirmado via validateActivePairPools na V25).
--
--   Ações:
--   1. cbBTC/USDC: migra dex_protocol V4→V3, aumenta trade_size para $200,
--      reduz min_net_profit para $0.05, migra CEX de OKX → Binance BTCUSDT PERP.
--      cex_base_decimals=3 (Binance BTCUSDT PERP stepSize=0.001 BTC).
--      Price feed CEX (cex_price_feed_product_id='BTC-USDT') mantido — já está
--      em multi-pair.extra-price-feed-products no YAML.
--
--   2. ETH/USDC: reduz min_net_profit de $0.25 → $0.05.
--      Gas na Base ~$0.002-0.005/trade; $0.05 mantém margem positiva segura.
--
-- Rollback:
--   UPDATE pair_configs SET enabled=false, dex_protocol='UNISWAP_V4',
--          cex_base_decimals=6, trade_size_usd=100.00, min_net_profit_usd=0.10
--   WHERE id='CBBTC/USDC';
--   DELETE FROM pair_cex_configs WHERE pair_id='CBBTC/USDC' AND exchange_id='BINANCE';
--   INSERT INTO pair_cex_configs (pair_id,exchange_id,product_id,trade_type,max_funding_rate_pct)
--   VALUES ('CBBTC/USDC','OKX','BTC-USDT-SWAP','PERP',0.001000);
--   UPDATE pair_configs SET min_net_profit_usd=0.25 WHERE id='ETH/USDC';
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. Ativar cbBTC/USDC: V4 → V3, Binance, parâmetros otimizados ────────────
UPDATE pair_configs
SET enabled            = true,
    dex_protocol       = 'UNISWAP_V3',
    cex_base_decimals  = 3,       -- Binance BTCUSDT PERP stepSize=0.001 BTC
    trade_size_usd     = 200.00,
    min_net_profit_usd = 0.05
WHERE id = 'CBBTC/USDC';

-- ── 2. Migrar CEX: remover OKX legado (V24), adicionar Binance PERP ──────────
DELETE FROM pair_cex_configs
WHERE pair_id = 'CBBTC/USDC' AND exchange_id = 'OKX';

INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('CBBTC/USDC', 'BINANCE', 'BTCUSDT', 'PERP', 0.000500)
ON CONFLICT (pair_id, exchange_id) DO UPDATE
    SET product_id           = 'BTCUSDT',
        trade_type           = 'PERP',
        max_funding_rate_pct = 0.000500;

-- ── 3. Otimizar ETH/USDC: reduzir lucro mínimo $0.25 → $0.05 ────────────────
UPDATE pair_configs
SET min_net_profit_usd = 0.05
WHERE id = 'ETH/USDC';
