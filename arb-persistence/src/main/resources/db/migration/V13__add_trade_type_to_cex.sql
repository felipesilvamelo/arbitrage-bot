-- V13: Adiciona coluna trade_type à tabela pair_cex_configs
-- Suporta execução via contrato perpétuo (PERP) como alternativa ao SPOT.
-- Default 'SPOT' garante backward compatibility total com todos os pares existentes.
ALTER TABLE pair_cex_configs
    ADD COLUMN trade_type VARCHAR(10) NOT NULL DEFAULT 'SPOT';
