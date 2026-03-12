CREATE TABLE equity_snapshots (
    id            BIGSERIAL    PRIMARY KEY,
    recorded_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    trigger       VARCHAR(32)  NOT NULL,          -- 'STARTUP'

    -- DEX (on-chain, Base L2) — ativo operacional DEX é USDC
    dex_usdc      NUMERIC(20, 6),
    dex_total_usd NUMERIC(20, 4),                 -- igual a dex_usdc (USDC ≈ USD 1:1)

    -- CEX (OKX)
    cex_eth       NUMERIC(20, 8),
    cex_usdt      NUMERIC(20, 4),
    cex_total_usd NUMERIC(20, 4),                 -- cex_eth * eth_price_usd + cex_usdt

    -- Agregado
    eth_price_usd NUMERIC(20, 4),
    total_usd     NUMERIC(20, 4)                  -- dex_total_usd + cex_total_usd
);

CREATE INDEX idx_equity_snapshots_recorded_at ON equity_snapshots (recorded_at DESC);
