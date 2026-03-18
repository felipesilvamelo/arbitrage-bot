-- V14: Adiciona threshold de funding rate para trades PERP em pair_cex_configs.
--
-- max_funding_rate_pct: taxa de funding adversa máxima tolerada por período de 8h (valor absoluto).
--   Ex: 0.001000 = 0.10% → se |funding_rate| > 0.10% E a direção for adversa,
--   o trade PERP é rejeitado pelo ArbEngine com SKIP[TOXIC_FUNDING_RATE].
--
-- "Adverso" depende da direção do trade:
--   DEX_SELL (LONG na CEX) → paga quando fundingRate > 0
--   DEX_BUY  (SHORT na CEX) → paga quando fundingRate < 0
--
-- Default 0.001 (0.10%) é um threshold conservador:
--   0.10% por período × 3 períodos/dia × 365 dias = ~109% ao ano
--   Uma taxa adversa acima deste patamar elimina rapidamente qualquer spread de arbitragem.
ALTER TABLE pair_cex_configs
    ADD COLUMN max_funding_rate_pct DECIMAL(10,6) NOT NULL DEFAULT 0.001000;
