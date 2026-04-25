-- ──────────────────────────────────────────────────────────────────────────────
-- V36: Reconciliar estado de pair_configs aplicado manualmente em produção.
--
-- Contexto (2026-04-25):
--   Auditoria do banco (Postgres local arbbot) revelou divergências entre o
--   estado atual e o que as migrations versionadas produziriam. Estas mudanças
--   foram aplicadas via UPDATE manual ao longo de Abril/2026 conforme o bot
--   evoluía em shadow mode (Binance PERP). Esta migration documenta o estado
--   real via código, garantindo que qualquer ambiente novo (CI, staging,
--   reinstalação local) reproduza fielmente os parâmetros operacionais
--   atuais sem depender de UPDATEs ad-hoc.
--
--   Drifts reconciliados (estado atual ← estado pós-migration anterior):
--
--   1. ETH/USDC — endurecimento de filtro:
--        min_net_profit_usd: 0.05 (V32) → 0.25
--        trade_size_usd:     (V4)       → 2000.00
--      Why: V32 deixou min_net muito apertado ($0.05 sobre break-even ~$3 em
--      $2k notional → trades passavam com margem operacional negligível e eram
--      sensíveis a slippage CEX). Subir para $0.25 mantém ~80% de margem sobre
--      break-even em trades observados. trade_size $2k aproveita liquidez
--      profunda do pool V3 fee=500 (1.34T) sem price impact relevante.
--
--   2. CBBTC/USDC — desabilitado:
--        enabled: true (V32) → false
--      Why: análise de 24/04/2026 mostrou ROI/hora ~0.17% com hold 2h29m e
--      apenas 1 trade no dia (vs 9 ETH no mesmo período). Spread em V3
--      fee=100 não compensa o capital travado. Mantém o registro para
--      reativação rápida via UPDATE pair_configs SET enabled=true.
--
--   3. AAVE/USDC — sizing operacional:
--        trade_size_usd:     100.00 (V30) → 750.00
--        min_net_profit_usd: 0.05   (V30) → 0.10
--      Why: $100 de notional com pool V3 fee=3000 (custo $0.30) + Binance
--      fees (~$0.75) inviabiliza qualquer spread realista. $750 com min_net
--      $0.10 mantém custos relativos razoáveis e exige spread efetivo > 0.15%.
--
--   4. VIRTUAL/USDC — sizing operacional:
--        trade_size_usd:     100.00 (V30) → 750.00
--        min_net_profit_usd: 0.05   (V30) → 0.10
--      Why: idêntico ao AAVE — V3 fee=3000 exige notional maior para
--      diluir custos fixos.
--
--   5. LINK/USDC — sizing operacional:
--        trade_size_usd:     (V4)   → 1000.00
--        min_net_profit_usd: (V4)   → 0.10
--      Why: pool V3 fee=3000 com liquidez ~3.1T comporta $1k sem price
--      impact. Threshold $0.10 alinha com os outros pares fee=3000.
--
-- Nenhum DDL é alterado — apenas UPDATEs idempotentes em pair_configs.
-- pair_cex_configs já está alinhado com V30/V32/V33 — nenhum drift detectado.
--
-- Rollback (volta ao estado das migrations V30/V32):
--   UPDATE pair_configs SET min_net_profit_usd = 0.05, trade_size_usd = 1000.00 WHERE id = 'ETH/USDC';
--   UPDATE pair_configs SET enabled = true WHERE id = 'CBBTC/USDC';
--   UPDATE pair_configs SET trade_size_usd = 100.00, min_net_profit_usd = 0.05 WHERE id IN ('AAVE/USDC','VIRTUAL/USDC');
-- ──────────────────────────────────────────────────────────────────────────────

-- ── 1. ETH/USDC: endurecer filtro de lucro mínimo + sizing operacional ──────
UPDATE pair_configs
SET min_net_profit_usd = 0.25,
    trade_size_usd     = 2000.00
WHERE id = 'ETH/USDC';

-- ── 2. CBBTC/USDC: desabilitar (ROI/hora insuficiente em V3 fee=100) ────────
UPDATE pair_configs
SET enabled = false
WHERE id = 'CBBTC/USDC';

-- ── 3. AAVE/USDC: sizing operacional (V3 fee=3000 exige notional maior) ────
UPDATE pair_configs
SET trade_size_usd     = 750.00,
    min_net_profit_usd = 0.10
WHERE id = 'AAVE/USDC';

-- ── 4. VIRTUAL/USDC: sizing operacional (V3 fee=3000 exige notional maior) ─
UPDATE pair_configs
SET trade_size_usd     = 750.00,
    min_net_profit_usd = 0.10
WHERE id = 'VIRTUAL/USDC';

-- ── 5. LINK/USDC: sizing operacional alinhado com pares fee=3000 ───────────
UPDATE pair_configs
SET trade_size_usd     = 1000.00,
    min_net_profit_usd = 0.10
WHERE id = 'LINK/USDC';
