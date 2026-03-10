CREATE TABLE hedge_journal (
    id               UUID        PRIMARY KEY,
    pair             VARCHAR(20) NOT NULL,
    client_order_id  VARCHAR(64) NOT NULL UNIQUE,
    cex_order_id     VARCHAR(64),
    direction        VARCHAR(10) NOT NULL,
    size_base        NUMERIC(30,10) NOT NULL,
    filled           BOOLEAN        NOT NULL DEFAULT false,
    filled_size      NUMERIC(30,10),
    avg_fill_price   NUMERIC(18,8),
    created_at       TIMESTAMPTZ    NOT NULL DEFAULT now(),
    resolved_at      TIMESTAMPTZ
);
CREATE INDEX idx_hedge_journal_pending ON hedge_journal(filled, resolved_at)
    WHERE filled = false AND resolved_at IS NULL;
CREATE INDEX idx_hedge_journal_client_order_id ON hedge_journal(client_order_id);
