-- ──────────────────────────────────────────────────────────────────────────────
-- V16: Suporte a Binance PERP, status ORPHAN e TTL de startup_runs.
--
-- Contexto:
--   1. Binance PERP para ETH/USDC:
--      Adiciona Binance como exchange candidata PERP para o par ETH/USDC.
--      Binance Futures usa contrato perpétuo ETHUSDT (1x = 1 ETH).
--      Requer BINANCE_ENABLED=true + BINANCE_API_KEY + BINANCE_SECRET_KEY no .env.
--      funding rate threshold: 0.001 (0.10%) por período de 8h — threshold conservador
--      para garantir que funding adverso não eroda o spread capturado.
--
--   2. Status ORPHAN no hedge_journal:
--      Documenta a semântica de ORPHAN na constraint de check.
--      ORPHAN = DEX confirmou on-chain, CEX esgotou todos os retries sem fill.
--      Requer intervenção manual. ExitEngine ignora entradas ORPHAN.
--      O status ORPHAN já é suportado pelo enum HedgeStatus (adicionado em Kotlin).
--
--   3. TTL em startup_runs:
--      Limpa registros de startup mais antigos que 90 dias para evitar crescimento
--      ilimitado da tabela. Executado como parte da migration (idempotente).
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. Binance PERP para ETH/USDC ────────────────────────────────────────────
-- Insere ou atualiza o candidato Binance para o par ETH/USDC com trade_type=PERP.
-- Se já existir uma entrada SPOT da Binance para este par, converte para PERP.
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id, trade_type, max_funding_rate_pct)
VALUES ('ETH/USDC', 'BINANCE', 'ETHUSDT', 'PERP', 0.001000)
ON CONFLICT (pair_id, exchange_id)
DO UPDATE SET
    product_id          = 'ETHUSDT',
    trade_type          = 'PERP',
    max_funding_rate_pct = 0.001000;

-- ── 2. Status ORPHAN — documentação via constraint ────────────────────────────
-- O status ORPHAN representa split-fill definitivo: DEX confirmou, CEX não preencheu.
-- A CHECK constraint garante que apenas valores conhecidos são persistidos,
-- protegendo contra bugs de serialização de enum.
ALTER TABLE hedge_journal
    ADD CONSTRAINT chk_hedge_journal_status
    CHECK (status IN ('OPEN', 'CLOSING', 'CLOSED', 'ORPHAN'));

-- ── 3. TTL de startup_runs — limpa registros antigos ─────────────────────────
-- Remove entradas de startup com mais de 90 dias. Seguro: apenas dados de auditoria,
-- sem impacto em operação. Executado uma vez na migration — o TTL real deve ser
-- implementado via pg_cron ou tarefa agendada para remoção contínua.
DELETE FROM startup_runs
WHERE started_at < NOW() - INTERVAL '90 days';

-- ── Comentários ──────────────────────────────────────────────────────────────
COMMENT ON CONSTRAINT chk_hedge_journal_status ON hedge_journal
    IS 'OPEN=ativa; CLOSING=CAS reservado; CLOSED=encerrada; ORPHAN=split-fill definitivo (requer intervenção manual).';
