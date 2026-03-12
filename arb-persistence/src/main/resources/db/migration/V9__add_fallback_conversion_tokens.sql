-- ──────────────────────────────────────────────────────────────────────────────
-- Adiciona lista de tokens alternativos para conversão oportunista no CEX.
--
-- Quando o token base do par (ex: LINK) está insuficiente para cobrir o
-- shortfall de USDT, o engine itera pelos tokens de fallback configurados
-- (ex: ETH) e vende o primeiro viável antes de executar o arb.
--
-- Formato JSON: [{"symbol":"ETH","productId":"ETH-USDT","baseDecimals":6}]
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE pair_configs
    ADD COLUMN cex_fallback_conversion_tokens TEXT NOT NULL DEFAULT '[]';
