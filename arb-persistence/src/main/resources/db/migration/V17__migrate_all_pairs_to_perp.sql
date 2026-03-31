-- ──────────────────────────────────────────────────────────────────────────────
-- V17: Migrar todos os pares CEX da OKX para execução em Futuros Perpétuos (PERP).
--
-- Contexto (Março de 2026):
--   O bot de arbitragem agora possui um ExitEngine de derivativos maduro e resiliente 
--   (Break-Even Mode, Hard Timeouts e Dynamic Funding Guards), tornando a operação 
--   completamente segura para contas de pequeno e médio valor (HFT Low-Cap).
--   Aproveitar eficiência de capital e os hedges sintéticos através de margem 
--   alavancada e cross agora faz parte do roteiro de risk management do bot.
--
-- Execução:
--   1. Altera o product_id da OKX injetando os contratos derivativos (-SWAP).
--   2. Registra trade_type = 'PERP' para que o robô injete margin mode = cross, 
--      hedge positions e preencha lot sizing ao invés de base token nativo.
-- ──────────────────────────────────────────────────────────────────────────────

UPDATE pair_cex_configs
SET 
    product_id = product_id || '-SWAP',
    trade_type = 'PERP'
WHERE exchange_id = 'OKX' 
  AND trade_type = 'SPOT'
  AND product_id NOT LIKE '%-SWAP';
