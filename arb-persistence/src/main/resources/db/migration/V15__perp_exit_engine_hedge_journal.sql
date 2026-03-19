-- ──────────────────────────────────────────────────────────────────────────────
-- V15: Suporte completo a PERP e Exit Engine no hedge_journal.
--
-- Contexto:
--   1. Fixes críticos de segurança PERP:
--      - trade_type: necessário para que HedgeReconciliationService inverta
--        posições PERP corretamente (OKX SWAP requer posSide oposto, não uma
--        ordem nova SPOT). Sem este campo, uma posição PERP órfã causa abertura
--        de nova posição em vez de fechar a existente.
--
--   2. Exit Engine (ExitEngineService):
--      - status: máquina de estados OPEN → CLOSING → CLOSED.
--        CLOSING é o "compare-and-set" que garante idempotência — impede que
--        dois ticks concorrentes do scheduler fechem a mesma posição duas vezes.
--      - accumulated_funding_fees: acumulado de funding payments para pares PERP.
--        Creditado pelo CexFundingRateService e descontado no estimatedExitPnl.
--      - exit_dex_price, exit_cex_price: preços reais de execução no fechamento.
--        Gravados pelo closeHedgePosition após confirmação de ambas as pernas.
--
--   3. Observabilidade:
--      - trade_executions.trade_type: permite filtrar P&L por modalidade (SPOT vs PERP)
--        e auditar performance de cada estratégia separadamente.
-- ──────────────────────────────────────────────────────────────────────────────

-- ── hedge_journal ────────────────────────────────────────────────────────────

ALTER TABLE hedge_journal
    ADD COLUMN trade_type VARCHAR(10) NOT NULL DEFAULT 'SPOT';

ALTER TABLE hedge_journal
    ADD COLUMN status VARCHAR(10) NOT NULL DEFAULT 'OPEN';

UPDATE hedge_journal SET status = 'CLOSED' WHERE resolved_at IS NOT NULL;

ALTER TABLE hedge_journal
    ADD COLUMN accumulated_funding_fees DECIMAL(18, 8);

ALTER TABLE hedge_journal
    ADD COLUMN exit_dex_price DECIMAL(18, 8);

ALTER TABLE hedge_journal
    ADD COLUMN exit_cex_price DECIMAL(18, 8);

CREATE INDEX idx_hedge_journal_open
    ON hedge_journal (status, pair)
    WHERE status = 'OPEN';

-- ── trade_executions ─────────────────────────────────────────────────────────

ALTER TABLE trade_executions
    ADD COLUMN trade_type VARCHAR(10) NOT NULL DEFAULT 'SPOT';

-- ── Comentários ──────────────────────────────────────────────────────────────

COMMENT ON COLUMN hedge_journal.trade_type
    IS 'SPOT ou PERP. Obrigatório para HedgeReconciliationService reverter posições corretamente.';
COMMENT ON COLUMN hedge_journal.status
    IS 'OPEN = ativa; CLOSING = CAS reservado pelo ExitEngine; CLOSED = encerrada.';
COMMENT ON COLUMN hedge_journal.accumulated_funding_fees
    IS 'Soma de funding fees pagos desde a abertura. Apenas PERP. Descontado no estimatedExitPnl.';
COMMENT ON COLUMN hedge_journal.exit_dex_price
    IS 'Preço DEX on-chain confirmado no fechamento. NULL se posição ainda aberta.';
COMMENT ON COLUMN hedge_journal.exit_cex_price
    IS 'Preço médio de fill CEX no fechamento. NULL se posição ainda aberta.';
COMMENT ON COLUMN trade_executions.trade_type
    IS 'SPOT ou PERP. Permite análise de P&L por modalidade.';
