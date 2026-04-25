-- ──────────────────────────────────────────────────────────────────────────────
-- V34: Tabela de auditoria de posições CEX abertas (estado remoto refletido).
--
-- Esta tabela é o "espelho" do estado que a exchange reporta (Binance
-- /fapi/v2/positionRisk, OKX /api/v5/account/positions). É mantida por
-- upsert periódico pelo CexPositionSyncService e serve como camada 1 do
-- fluxo de monitoramento delta-neutro (estado = agora).
--
-- Para trilha temporal (histórico plotável) ver V35 (perp_position_snapshots).
--
-- ID = "${exchange_id}_${symbol}" — estável para o tempo de vida da posição.
-- Reabertura sobrescreve (intencional — auditoria histórica fica no snapshots).
-- ──────────────────────────────────────────────────────────────────────────────

CREATE TABLE cex_open_positions (
    id                  VARCHAR(64)    PRIMARY KEY,
    exchange_id         VARCHAR(32)    NOT NULL,
    symbol              VARCHAR(32)    NOT NULL,
    position_amt        NUMERIC(30,10) NOT NULL,
    entry_price         NUMERIC(18,8)  NOT NULL,
    mark_price          NUMERIC(18,8)  NOT NULL,
    liquidation_price   NUMERIC(18,8)  NOT NULL,
    unrealized_pnl      NUMERIC(18,8)  NOT NULL,
    leverage            INT            NOT NULL DEFAULT 1,
    isolated_margin     NUMERIC(18,8)  NOT NULL DEFAULT 0,
    margin_type         VARCHAR(16)    NOT NULL DEFAULT 'cross',
    update_time         BIGINT         NOT NULL,
    last_sync_at        BIGINT         NOT NULL,
    matched_hedge_id    VARCHAR(36)
);

CREATE INDEX ix_cex_open_positions_exchange         ON cex_open_positions (exchange_id);
CREATE INDEX ix_cex_open_positions_exchange_symbol  ON cex_open_positions (exchange_id, symbol);
CREATE INDEX ix_cex_open_positions_matched_hedge    ON cex_open_positions (matched_hedge_id)
    WHERE matched_hedge_id IS NOT NULL;

COMMENT ON TABLE  cex_open_positions IS
    'Espelho do estado de posições abertas reportado pelas exchanges. '
    'Atualizado periodicamente pelo CexPositionSyncService (camada 1 — estado).';
COMMENT ON COLUMN cex_open_positions.matched_hedge_id IS
    'ID do hedge local em hedge_journal que corresponde a esta posição CEX, '
    'quando encontrado por símbolo. Nulo indica possível órfã na CEX.';
