-- ──────────────────────────────────────────────────────────────────────────────
-- V28: Desabilitar todos os pares Uniswap V4
--
-- Contexto (2026-04):
--   A feature branch feat/uniswap-v3-multi-protocol-adapter está sendo validada
--   exclusivamente com pares V3. Os pares V4 (ETH/USDC e CBBTC/USDC) são
--   desabilitados temporariamente para isolar o teste do adapter V3.
--
--   UNI/USDC também foi investigado nos 4 fee tiers V3 na Base:
--     - fee=100, 500, 3000: liquidez=0 (pools sem uso)
--     - fee=10000: liquidez=~$74k MAS preço=$3.18 vs mercado=$8 (pool inicializado
--       com preço errado, mesmo padrão do V4 UNI/USDC) — NÃO ativado.
--
--   Único par ativo após esta migration: LINK/USDC (V3, fee=3000).
--
-- Para reabilitar pares V4:
--   1. Verifique se os pools V4 possuem liquidez e preço correto
--   2. Execute: UPDATE pair_configs SET enabled = true WHERE dex_protocol = 'UNISWAP_V4';
--   3. Reinicie o bot
-- ──────────────────────────────────────────────────────────────────────────────
UPDATE pair_configs
SET enabled = false
WHERE dex_protocol = 'UNISWAP_V4';
