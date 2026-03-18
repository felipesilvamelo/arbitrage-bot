-- Adiciona identificador da exchange CEX ao hedge_journal.
-- DEFAULT 'OKX' garante retrocompatibilidade com entradas existentes (mono-CEX).
ALTER TABLE hedge_journal
    ADD COLUMN exchange_id VARCHAR(20) NOT NULL DEFAULT 'OKX';
