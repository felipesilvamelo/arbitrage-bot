-- ──────────────────────────────────────────────────────────────────────────────
-- Remove FK constraint incompatível com gravação assíncrona paralela.
--
-- equityRecorder e tradeRecorder são ambos @Async fire-and-forget —
-- o snapshot de equity pode chegar ao banco antes do trade ser gravado,
-- causando violação da constraint (SQLState 23503).
--
-- source_trade_id permanece como referência soft: o UUID ainda identifica
-- o trade que gerou o snapshot, mas sem enforcement de FK.
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE equity_snapshots
    DROP CONSTRAINT equity_snapshots_source_trade_id_fkey;
