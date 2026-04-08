-- Adiciona colunas de friction costs CEX (taker fees de entrada e saída) ao journal de hedges.
-- Nullable para retrocompatibilidade com registros anteriores à V31.
ALTER TABLE hedge_journal
    ADD COLUMN IF NOT EXISTS entry_cex_fee_usd NUMERIC(18, 8),
    ADD COLUMN IF NOT EXISTS exit_cex_fee_usd  NUMERIC(18, 8);
