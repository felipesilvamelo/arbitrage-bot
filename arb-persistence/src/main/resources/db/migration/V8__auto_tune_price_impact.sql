-- ──────────────────────────────────────────────────────────────────────────────
-- V8: Torna price_impact_est_pct nullable para suportar calibração automática.
--
-- NULL = não calibrado ainda; engine usa DEFAULT_PRICE_IMPACT_EST_PCT (0.0005).
-- Valor não-nulo = calibrado pelo ThresholdCalibrationRunner com base na
-- liquidez real da pool Uniswap V4 no startup.
--
-- Quando arbitrage.auto-tune.overwrite=false (padrão), o runner só escreve
-- se o valor ainda for NULL — preservando overrides manuais e valores de runs
-- anteriores. Com overwrite=true, recalibra em todo startup.
-- ──────────────────────────────────────────────────────────────────────────────
ALTER TABLE pair_configs
    ALTER COLUMN price_impact_est_pct DROP NOT NULL,
    ALTER COLUMN price_impact_est_pct DROP DEFAULT;

COMMENT ON COLUMN pair_configs.price_impact_est_pct
    IS 'Floor/fallback de impacto de preço DEX. NULL = não calibrado (engine usa 0.0005). Calibrado pelo ThresholdCalibrationRunner no startup com base na liquidez real da pool.';
