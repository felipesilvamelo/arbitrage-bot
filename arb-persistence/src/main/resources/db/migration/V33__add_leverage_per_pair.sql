-- ──────────────────────────────────────────────────────────────────────────────
-- V33: Alavancagem per-par para contratos PERP (Onda 1 — Foundation).
--
-- Contexto (Abril de 2026):
--   Até agora o bot operava delta-neutra a 1x efetivo: cada $10k de nocional na
--   DEX exigia $10k de USDT bloqueado como colateral na CEX. A matemática de
--   margem em `PerpMarginService` e `CexInventoryService` assumia leverage 1x
--   independentemente do que a exchange estava configurada (cross margin).
--
--   Esta migration introduz a coluna `leverage` por par, permitindo ao bot
--   calcular corretamente o requisito de margem como (notional / leverage).
--   Com leverage 2x uniforme em todos os pares PERP, ~50% do capital CEX fica
--   liberado para realocação no lado DEX (mais USDC em Base para abrir mais
--   posições simultâneas).
--
-- Segurança:
--   - Default 1x mantém backward compatibility para qualquer novo par inserido
--     sem leverage explícito.
--   - Apenas pares com `trade_type = 'PERP'` recebem leverage 2x nesta migration.
--   - O enforcer de startup (`CexLeverageEnforcerCheck`) propaga o leverage para
--     a exchange via `setLeverage()` antes do bot começar a operar.
--   - A Onda 2 (observabilidade de margem + PerpMarginHealthCheck) é obrigatória
--     antes de habilitar 2x em produção — vide plano em docs/architecture.md.
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE pair_cex_configs
    ADD COLUMN leverage INT NOT NULL DEFAULT 1;

UPDATE pair_cex_configs
SET leverage = 2
WHERE trade_type = 'PERP';

COMMENT ON COLUMN pair_cex_configs.leverage IS
    'Alavancagem cross margin aplicada a este par na CEX (default 1x). '
    'Para PERP, valores > 1x reduzem o requisito de margem local para '
    '(notional / leverage), liberando capital para o lado DEX.';
