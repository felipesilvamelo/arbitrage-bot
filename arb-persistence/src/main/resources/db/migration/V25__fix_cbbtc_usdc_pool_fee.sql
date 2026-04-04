-- ──────────────────────────────────────────────────────────────────────────────
-- V25: Corrigir pool_fee e pool_tick_spacing do par cbBTC/USDC
--
-- Contexto (2026-04):
--   A V24 configurou pool_fee=500 / pool_tick_spacing=10 com base nos dados
--   da GeckoTerminal. Porém, ao iniciar o bot, o validateActivePairPools
--   detectou que o pool ativo on-chain é fee=100 / tickSpacing=1:
--
--     [MULTI-PAR][CBBTC/USDC] FEE TIER DIVERGENTE
--     YAML: pool-fee=500 pool-tick-spacing=10
--     On-chain: pool-fee=100 pool-tick-spacing=1
--     Preço atual: 66934.2048 USDC
--
--   O pool fee=100 (0.01%) / tickSpacing=1 é o pool com liquidez real e
--   preço de mercado válido (~$66.9K no momento da detecção).
--   O pool fee=500 não possui liquidez suficiente para ter sqrtPriceX96 > 0.
--
-- Não é necessário alterar multi_fee_enabled — já está false na V24.
-- O pool fee=100 será usado exclusivamente.
-- ──────────────────────────────────────────────────────────────────────────────
UPDATE pair_configs
SET pool_fee          = 100,
    pool_tick_spacing = 1
WHERE id = 'CBBTC/USDC';
