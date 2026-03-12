-- ──────────────────────────────────────────────────────────────────────────────
-- Liga cada snapshot de equity ao trade que o gerou.
--
-- source_trade_id = NULL  → snapshot de STARTUP (sem trade associado)
-- source_trade_id = UUID  → snapshot gravado após o trade bem-sucedido
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE equity_snapshots
    ADD COLUMN source_trade_id UUID NULL
        REFERENCES trade_executions(id) ON DELETE SET NULL;

CREATE INDEX idx_equity_snapshots_trade
    ON equity_snapshots (source_trade_id)
    WHERE source_trade_id IS NOT NULL;
