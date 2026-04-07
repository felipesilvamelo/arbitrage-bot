-- ──────────────────────────────────────────────────────────────────────────────
-- V27: Ativar LINK/USDC via Uniswap V3 para teste em shadow mode
--
-- Contexto (2026-04):
--   A branch feat/uniswap-v3-multi-protocol-adapter introduz suporte a múltiplos
--   protocolos DEX por par (V26 adicionou a coluna dex_protocol).
--
--   LINK/USDC foi desabilitado na V23 pois a pool V4 fee=100 na Base tem liquidez
--   insuficiente — preço DEX congelava em $9.0175 enquanto o mercado CEX movia.
--
--   Uniswap V3 LINK/USDC na Base:
--     - Pool fee=3000 (0.3%): 0x08C049F958E7d1f1b7ae44466b80d7773cA09c8e
--     - Liquidez ativa: ~3.1e16 (única pool V3 com liquidez on Base)
--     - Tick spacing: 60 (padrão fee=3000)
--
--   Ação:
--     1. Migrar par para dex_protocol='UNISWAP_V3'
--     2. Atualizar pool_fee=3000 e pool_tick_spacing=60 (fee tier com liquidez)
--     3. Reabilitar par (enabled=true) para monitoramento em shadow mode
--
-- Para desativar: UPDATE pair_configs SET enabled = false WHERE id = 'LINK/USDC';
-- Para reverter para V4: UPDATE pair_configs SET dex_protocol = 'UNISWAP_V4',
--   pool_fee = 100, pool_tick_spacing = 1, enabled = false WHERE id = 'LINK/USDC';
-- ──────────────────────────────────────────────────────────────────────────────

UPDATE pair_configs
SET dex_protocol       = 'UNISWAP_V3',
    pool_fee           = 3000,
    pool_tick_spacing  = 60,
    enabled            = true
WHERE id = 'LINK/USDC';
