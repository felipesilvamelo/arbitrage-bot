CREATE TABLE trade_executions (
    id              UUID        PRIMARY KEY,
    pair            VARCHAR(20) NOT NULL,
    direction       VARCHAR(10) NOT NULL,
    size_base       NUMERIC(30,10) NOT NULL,
    size_usd        NUMERIC(18,4)  NOT NULL,
    dex_price       NUMERIC(18,8)  NOT NULL,
    cex_price       NUMERIC(18,8)  NOT NULL,
    net_profit_usd  NUMERIC(18,4)  NOT NULL,
    gas_cost_usd    NUMERIC(18,4)  NOT NULL,
    cex_fee_usd     NUMERIC(18,4)  NOT NULL,
    pool_fee_usd    NUMERIC(18,4)  NOT NULL,
    latency_ms      BIGINT         NOT NULL,
    dex_tx_hash     VARCHAR(66),
    cex_order_id    VARCHAR(64),
    success         BOOLEAN        NOT NULL DEFAULT false,
    executed_at     TIMESTAMPTZ    NOT NULL DEFAULT now()
);
CREATE INDEX idx_trade_executions_pair        ON trade_executions(pair);
CREATE INDEX idx_trade_executions_executed_at ON trade_executions(executed_at DESC);
CREATE INDEX idx_trade_executions_success     ON trade_executions(success);
