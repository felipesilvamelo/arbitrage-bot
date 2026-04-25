-- ──────────────────────────────────────────────────────────────────────────────
-- V35: Trilha temporal append-only de posições PERP + view consolidada ao vivo.
--
-- Motivação:
--   A tabela `cex_open_positions` (V34) guarda apenas o estado atual. Para
--   auditoria delta-neutra, investigação post-mortem e gráficos, precisamos
--   de trilha temporal — especialmente para entender curvas de proximidade de
--   liquidação, funding acumulado e PnL estimado ao longo do tempo.
--
--   Esta migration introduz:
--     1. `perp_position_snapshots` — append-only, um registro a cada tick
--        do PerpPositionMonitoringService (default 15s).
--     2. `v_perp_positions_live` — view que consolida em tempo real:
--          - hedge_journal (estado local: entry, funding acumulado, fees)
--          - cex_open_positions (estado remoto: mark, liq, unrealized)
--          - último snapshot (derivados: liq_buffer_pct, estimated_net_pnl_usd)
--        Fonte única para dashboards/TUI consumirem.
-- ──────────────────────────────────────────────────────────────────────────────

CREATE TABLE perp_position_snapshots (
    id                        BIGSERIAL     PRIMARY KEY,
    hedge_id                  UUID          NOT NULL REFERENCES hedge_journal(id),
    snapshot_ts               TIMESTAMPTZ   NOT NULL DEFAULT now(),
    exchange_id               VARCHAR(32)   NOT NULL,
    symbol                    VARCHAR(32)   NOT NULL,
    position_amt              NUMERIC(30,10) NOT NULL,
    mark_price                NUMERIC(18,8) NOT NULL,
    liquidation_price         NUMERIC(18,8) NOT NULL,
    unrealized_pnl_usd        NUMERIC(18,8) NOT NULL,
    leverage                  INT           NOT NULL,
    isolated_margin_usd       NUMERIC(18,8) NOT NULL,
    -- Derivados calculados no tick:
    liq_buffer_pct            NUMERIC(10,6),
    accumulated_funding_usd   NUMERIC(18,8),
    entry_cex_fee_usd         NUMERIC(18,8),
    estimated_net_pnl_usd     NUMERIC(18,8),
    -- Velocidade (delta por minuto do liq_buffer_pct) — null até ter 2 amostras.
    liq_buffer_velocity_pct_min NUMERIC(12,8)
);

CREATE INDEX ix_perp_snapshots_hedge_ts  ON perp_position_snapshots (hedge_id, snapshot_ts DESC);
CREATE INDEX ix_perp_snapshots_ts        ON perp_position_snapshots (snapshot_ts DESC);

COMMENT ON TABLE  perp_position_snapshots IS
    'Trilha temporal append-only de posições PERP abertas. Alimentada pelo '
    'PerpPositionMonitoringService a cada N segundos (default 15s). Usada para '
    'auditoria histórica, gráficos e post-mortem de liquidação.';
COMMENT ON COLUMN perp_position_snapshots.liq_buffer_pct IS
    '|mark_price - liquidation_price| / mark_price — 0.0 = liquidação iminente.';
COMMENT ON COLUMN perp_position_snapshots.estimated_net_pnl_usd IS
    'unrealized_pnl - accumulated_funding - entry_cex_fee (proxy de PnL líquido '
    'se fechasse agora, sem contar fee de saída estimada).';

-- ── View ao vivo: uma linha por hedge PERP aberto, com o último snapshot ──────
CREATE OR REPLACE VIEW v_perp_positions_live AS
SELECT
    h.id                              AS hedge_id,
    h.pair                            AS pair,
    h.exchange_id                     AS exchange_id,
    h.direction                       AS direction,
    h.size_base                       AS size_base,
    h.avg_fill_price                  AS entry_cex_price,
    h.entry_cex_fee_usd               AS entry_cex_fee_usd,
    h.accumulated_funding_fees        AS accumulated_funding_usd,
    h.created_at                      AS opened_at,
    cop.symbol                        AS cex_symbol,
    cop.position_amt                  AS cex_position_amt,
    cop.mark_price                    AS mark_price,
    cop.liquidation_price             AS liquidation_price,
    cop.unrealized_pnl                AS unrealized_pnl_usd,
    cop.leverage                      AS leverage,
    cop.isolated_margin               AS isolated_margin_usd,
    cop.margin_type                   AS margin_type,
    to_timestamp(cop.last_sync_at / 1000.0) AS cex_last_sync,
    s.snapshot_ts                     AS last_snapshot_ts,
    s.liq_buffer_pct                  AS liq_buffer_pct,
    s.liq_buffer_velocity_pct_min     AS liq_buffer_velocity_pct_min,
    s.estimated_net_pnl_usd           AS estimated_net_pnl_usd
FROM hedge_journal h
LEFT JOIN cex_open_positions cop
       ON cop.matched_hedge_id = h.id::text
LEFT JOIN LATERAL (
    SELECT * FROM perp_position_snapshots
    WHERE hedge_id = h.id
    ORDER BY snapshot_ts DESC
    LIMIT 1
) s ON true
WHERE h.status = 'OPEN'
  AND h.trade_type = 'PERP';

COMMENT ON VIEW v_perp_positions_live IS
    'Visão consolidada ao vivo de posições PERP abertas: hedge local + estado '
    'remoto CEX + últimos derivados. Fonte única para dashboards.';
