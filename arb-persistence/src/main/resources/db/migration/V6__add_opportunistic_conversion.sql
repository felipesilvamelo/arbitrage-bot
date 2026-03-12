-- ──────────────────────────────────────────────────────────────────────────────
-- Adiciona suporte à conversão oportunista no CEX por par.
--
-- Quando habilitado, o ArbEngine tenta converter apenas o shortfall de saldo
-- no CEX (via market order) antes de descartar uma oportunidade por falta de
-- saldo — viável somente quando spread > custo de conversão + minNetProfit.
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE pair_configs
    ADD COLUMN opportunistic_conversion_enabled BOOLEAN NOT NULL DEFAULT false;
