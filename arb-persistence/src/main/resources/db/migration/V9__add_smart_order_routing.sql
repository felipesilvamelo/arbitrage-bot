-- ──────────────────────────────────────────────────────────────────────────────
-- V9: Smart Order Routing — Multi-Fee Tier DEX + Multi-CEX
--
-- Contexto (2026-03):
--   Adiciona suporte a Smart Order Routing em duas dimensões:
--
--   1. multi_fee_enabled (DEX SOR):
--      Quando true, o ArbEngine escaneia todos os fee tiers V4 conhecidos
--      (0.01%, 0.05%, 0.3%, 1%) a cada ciclo e ataca o fee tier com maior
--      spread líquido (spread bruto − pool fee). Resolve fragmentação de liquidez
--      de altcoins (UNI/LINK) entre múltiplas pools.
--
--   2. cex_secondary_exchange / cex_secondary_product_id (CEX SOR):
--      Quando definido, o ArbEngine compara o order book da exchange primária (OKX)
--      com o desta exchange a cada ciclo e roteia para a que oferece melhor
--      bid (DEX_SELL) ou melhor ask (DEX_BUY). Resolve problema de book raso
--      na OKX para altcoins (ex: UNI desabilitado na V6 por self-arb).
--
--   Habilitar Binance requer: BINANCE_ENABLED=true + BINANCE_API_KEY + BINANCE_SECRET_KEY
--   e arbitrage.exchanges.binance.enabled=true no application.yml.
-- ──────────────────────────────────────────────────────────────────────────────

-- DEX SOR: flag por par (default false = comportamento atual preservado)
ALTER TABLE pair_configs ADD COLUMN IF NOT EXISTS multi_fee_enabled       BOOLEAN      NOT NULL DEFAULT FALSE;

-- CEX SOR: exchange secundária e product ID (null = routing desabilitado)
ALTER TABLE pair_configs ADD COLUMN IF NOT EXISTS cex_secondary_exchange   VARCHAR(20);
ALTER TABLE pair_configs ADD COLUMN IF NOT EXISTS cex_secondary_product_id VARCHAR(30);

-- Habilitar multi-fee SOR para altcoins com liquidez fragmentada
UPDATE pair_configs SET multi_fee_enabled = TRUE WHERE id IN ('LINK/USDC', 'UNI/USDC');
