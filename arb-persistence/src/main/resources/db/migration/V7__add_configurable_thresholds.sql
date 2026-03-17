-- ──────────────────────────────────────────────────────────────────────────────
-- V7: Thresholds configuráveis por par para self-arb e buffer de saldo CEX.
--
-- self_arb_threshold_pct: divergência máxima tolerada entre o fill real da CEX
--   e o preço de mercado após o trade antes de acionar alerta de self-arbitrage.
--   NULL = usa o valor padrão (DEFAULT_SELF_ARB_THRESHOLD = 0.02 = 2%).
--   Pares com menor liquidez (altcoins) podem exigir threshold maior (ex: 0.05).
--
-- cex_balance_buffer_pct: multiplicador aplicado na VERIFICAÇÃO de saldo USDT
--   da CEX antes de uma DEX_SELL (não infla a ordem — apenas a verificação prévia).
--   NULL = usa o valor padrão (1.005 = 0.5% de margem).
--   Pares mais voláteis podem exigir buffer maior (ex: 1.01 = 1%).
-- ──────────────────────────────────────────────────────────────────────────────
ALTER TABLE pair_configs
    ADD COLUMN IF NOT EXISTS self_arb_threshold_pct NUMERIC(10,6),
    ADD COLUMN IF NOT EXISTS cex_balance_buffer_pct  NUMERIC(10,6);

COMMENT ON COLUMN pair_configs.self_arb_threshold_pct
    IS 'Threshold de self-arb por par. NULL = DEFAULT_SELF_ARB_THRESHOLD (0.02 = 2%)';
COMMENT ON COLUMN pair_configs.cex_balance_buffer_pct
    IS 'Buffer multiplicador para verificação de saldo CEX. NULL = 1.005 (0.5%). Só afeta a verificação, nunca o sizing da ordem.';
