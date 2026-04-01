-- ──────────────────────────────────────────────────────────────────────────────
-- V20: Expande coluna status de VARCHAR(10) para VARCHAR(20).
--
-- Contexto:
--   A coluna status foi definida como VARCHAR(10) na V15 para suportar apenas
--   os valores: OPEN, CLOSING, CLOSED, ORPHAN (máx 7 chars).
--   A V18 adicionou SHADOW_OPEN (11 chars) e SHADOW_CLOSED (12 chars) na
--   CHECK constraint, mas esqueceu de expandir o tipo da coluna.
--   Resultado: DataIntegrityViolationException ao persistir shadow entries.
--
-- Fix: expande para VARCHAR(20) — margem suficiente para todos os status atuais
--   e futuros da máquina de estados de hedge.
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE hedge_journal
    ALTER COLUMN status TYPE VARCHAR(20);

COMMENT ON COLUMN hedge_journal.status
    IS 'Máquina de estados: OPEN | CLOSING | CLOSED | ORPHAN | SHADOW_OPEN | SHADOW_CLOSED (máx 13 chars)';
