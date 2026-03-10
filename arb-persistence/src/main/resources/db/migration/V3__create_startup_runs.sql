CREATE TABLE startup_runs (
    id           UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    started_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    profile      VARCHAR(20),
    checks_total INT         NOT NULL DEFAULT 0,
    checks_ok    INT         NOT NULL DEFAULT 0,
    success      BOOLEAN     NOT NULL DEFAULT false
);
