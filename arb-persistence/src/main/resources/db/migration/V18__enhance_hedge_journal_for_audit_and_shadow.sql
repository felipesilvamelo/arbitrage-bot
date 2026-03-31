-- ──────────────────────────────────────────────────────────────────────────────
-- V18: Auditoria Financeira e Full-Lifecycle Shadow Mode.
--
-- Contexto:
--   1. Transparência de P&L: Adiciona campos para rastrear o preço DEX de entrada,
--      custos de gas (In/Out) e o lucro líquido final calculado pelo bot.
--      Isso elimina a necessidade de cálculos manuais complexos no banco.
--
--   2. Shadow Mode Evoluído: Permite que posições simuladas sejam persistidas
--      e acompanhadas pelo ExitEngine sem afetar o balanço real de capital.
--      Novos status: SHADOW_OPEN, SHADOW_CLOSED.
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. Novos Campos de Auditoria ──────────────────────────────────────────
ALTER TABLE hedge_journal
    ADD COLUMN entry_dex_price     DECIMAL(18, 8),
    ADD COLUMN entry_gas_cost_usd  DECIMAL(18, 8),
    ADD COLUMN exit_gas_cost_usd   DECIMAL(18, 8),
    ADD COLUMN net_pnl_usd         DECIMAL(18, 8);

-- ── 2. Atualização da Máquina de Estados (Shadow Mode) ────────────────────
-- Remove a constraint antiga e adiciona a nova com suporte a Shadow.
ALTER TABLE hedge_journal DROP CONSTRAINT IF EXISTS chk_hedge_journal_status;

ALTER TABLE hedge_journal
    ADD CONSTRAINT chk_hedge_journal_status
    CHECK (status IN ('OPEN', 'CLOSING', 'CLOSED', 'ORPHAN', 'SHADOW_OPEN', 'SHADOW_CLOSED'));

-- ── 3. Índices de Performance para Shadow Mode ────────────────────────────
CREATE INDEX idx_hedge_journal_shadow_open
    ON hedge_journal (status, pair)
    WHERE status = 'SHADOW_OPEN';

-- ── Comentários ──────────────────────────────────────────────────────────────
COMMENT ON COLUMN hedge_journal.entry_dex_price IS 'Preço DEX (ETH/USDC) no momento da entrada (Hedge Opening).';
COMMENT ON COLUMN hedge_journal.entry_gas_cost_usd IS 'Custo de Gas estimado (DEX + CEX) na abertura da posição.';
COMMENT ON COLUMN hedge_journal.exit_gas_cost_usd IS 'Custo de Gas estimado (DEX + CEX) no fechamento da posição.';
COMMENT ON COLUMN hedge_journal.net_pnl_usd IS 'Lucro líquido FINAL (Spread - Fees - Gas - Funding). Calculado no fechamento.';
