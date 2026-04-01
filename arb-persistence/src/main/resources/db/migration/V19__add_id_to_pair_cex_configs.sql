-- ──────────────────────────────────────────────────────────────────────────────
-- V18: Adiciona coluna surrogate key `id` à tabela pair_cex_configs.
--
-- Contexto:
--   A entidade JPA PairCexConfigEntity utiliza @Id @GeneratedValue(IDENTITY)
--   sobre uma coluna `id BIGINT`, mas a tabela foi criada em V11 apenas com
--   chave primária composta (pair_id, exchange_id).
--
--   Esta migration corrige a divergência de schema sem alterar a unicidade
--   do negócio: (pair_id, exchange_id) é promovida a UNIQUE CONSTRAINT.
-- ──────────────────────────────────────────────────────────────────────────────

-- 1. Remove a chave primária composta existente
ALTER TABLE pair_cex_configs
    DROP CONSTRAINT pair_cex_configs_pkey;

-- 2. Adiciona coluna surrogate key com auto-incremento e define como PK
ALTER TABLE pair_cex_configs
    ADD COLUMN id BIGSERIAL PRIMARY KEY;

-- 3. Garante unicidade do par de negócio (pair_id, exchange_id)
ALTER TABLE pair_cex_configs
    ADD CONSTRAINT uq_pair_cex_configs_pair_exchange
    UNIQUE (pair_id, exchange_id);
