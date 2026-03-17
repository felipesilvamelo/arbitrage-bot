-- ──────────────────────────────────────────────────────────────────────────────
-- V10: Re-habilitar UNI/USDC com Binance como CEX secundária
--
-- Contexto (2026-03):
--   UNI/USDC foi desativado na V6 porque o order book da OKX era raso,
--   causando self-arbitrage (bot movia o próprio book). Com o Multi-CEX Router
--   implementado na V9, o bot agora roteia automaticamente para Binance quando
--   ela oferece melhor bid/ask para UNI, eliminando o problema de book raso.
--
--   Pré-requisitos para operar UNI/USDC com Binance:
--     1. BINANCE_ENABLED=true no ambiente de execução
--     2. BINANCE_API_KEY + BINANCE_SECRET_KEY configurados
--     3. arbitrage.exchanges.binance.enabled=true no application.yml
--     4. Verificar liquidez antes de operar em tamanho real:
--        GET /api/v1/sizing/UNI%2FUSDC?consecutiveTrades=1
--
--   Para desativar novamente: UPDATE pair_configs SET enabled = false WHERE id = 'UNI/USDC';
--   Para usar apenas OKX: UPDATE pair_configs SET cex_secondary_exchange = NULL WHERE id = 'UNI/USDC';
-- ──────────────────────────────────────────────────────────────────────────────
UPDATE pair_configs
SET
    enabled                   = TRUE,
    cex_secondary_exchange    = 'BINANCE',
    cex_secondary_product_id  = 'UNIUSDT'
WHERE id = 'UNI/USDC';
