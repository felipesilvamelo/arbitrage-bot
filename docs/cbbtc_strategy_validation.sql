-- ============================================================================
-- VALIDAÇÃO DE ESTRATÉGIA — cbBTC/USDC (Shadow Mode)
--
-- Objetivo: verificar se a estratégia captura spread real de arbitragem ou
-- apenas o basis do perpétuo BTC-USDT-SWAP (prêmio de funding rate).
--
-- Fluxo esperado:
--   Entrada: DEX_BUY (compra cbBTC no DEX) + SHORT BTC-USDT-SWAP na OKX
--   Lucro:   (avg_fill_price − entry_dex_price) capturado na entrada
--            + funding recebido como short (accumulated_funding_fees)
--            − spread de saída (exit_cex_price − exit_dex_price) se mercado reverteu
--            − gas + taxas DEX + taxas CEX
--
-- Execução: psql -U <user> -d <db> -f cbbtc_strategy_validation.sql
-- ============================================================================

-- ============================================================================
-- §1. RESUMO GERAL — quantas posições em cada status
-- ============================================================================
\echo ''
\echo '=== §1. RESUMO GERAL POR STATUS ==='

SELECT
    pair,
    trade_type,
    status,
    COUNT(*)                                     AS qty,
    MIN(created_at)::date                        AS primeira_entrada,
    MAX(created_at)::date                        AS ultima_entrada
FROM hedge_journal
WHERE pair = 'CBBTC/USDC'
GROUP BY pair, trade_type, status
ORDER BY status;


-- ============================================================================
-- §2. VIÉS DE DIREÇÃO — confirma se é sempre DEX_BUY
-- ============================================================================
\echo ''
\echo '=== §2. DISTRIBUIÇÃO DE DIREÇÃO ==='

SELECT
    direction,
    COUNT(*)                                                   AS qty,
    ROUND(COUNT(*) * 100.0 / SUM(COUNT(*)) OVER (), 1)        AS pct
FROM hedge_journal
WHERE pair = 'CBBTC/USDC'
GROUP BY direction
ORDER BY qty DESC;


-- ============================================================================
-- §3. SPREAD NA ENTRADA — basis perp vs dex spot
--
-- Para DEX_BUY (direction='BUY'):
--   entry_spread_pct = (avg_fill_price − entry_dex_price) / entry_dex_price × 100
--
-- Um spread sistematicamente positivo e estável indica que estamos capturando
-- o prêmio do perpétuo, não uma ineficiência de preço passageira.
-- ============================================================================
\echo ''
\echo '=== §3. SPREAD NA ENTRADA (basis CEX perp vs DEX spot) ==='

SELECT
    direction,
    COUNT(*)                                                         AS qty,
    ROUND(AVG(avg_fill_price - entry_dex_price), 2)                 AS basis_medio_usd,
    ROUND(
        AVG((avg_fill_price - entry_dex_price) / entry_dex_price * 100),
        4
    )                                                                AS basis_medio_pct,
    ROUND(
        MIN((avg_fill_price - entry_dex_price) / entry_dex_price * 100),
        4
    )                                                                AS basis_min_pct,
    ROUND(
        MAX((avg_fill_price - entry_dex_price) / entry_dex_price * 100),
        4
    )                                                                AS basis_max_pct,
    ROUND(
        STDDEV((avg_fill_price - entry_dex_price) / entry_dex_price * 100),
        4
    )                                                                AS basis_stddev_pct
FROM hedge_journal
WHERE pair = 'CBBTC/USDC'
  AND entry_dex_price IS NOT NULL
  AND avg_fill_price  IS NOT NULL
GROUP BY direction;


-- ============================================================================
-- §4. P&L REALIZADO — apenas posições SHADOW_CLOSED
-- ============================================================================
\echo ''
\echo '=== §4. P&L REALIZADO (SHADOW_CLOSED) ==='

SELECT
    COUNT(*)                                           AS posicoes_fechadas,
    -- P&L líquido calculado pelo bot
    ROUND(SUM(net_pnl_usd), 4)                         AS pnl_total_usd,
    ROUND(AVG(net_pnl_usd), 4)                         AS pnl_medio_usd,
    ROUND(MIN(net_pnl_usd), 4)                         AS pnl_min_usd,
    ROUND(MAX(net_pnl_usd), 4)                         AS pnl_max_usd,
    COUNT(*) FILTER (WHERE net_pnl_usd > 0)            AS trades_lucrativos,
    COUNT(*) FILTER (WHERE net_pnl_usd <= 0)           AS trades_prejuizo,
    ROUND(
        COUNT(*) FILTER (WHERE net_pnl_usd > 0) * 100.0 / COUNT(*),
        1
    )                                                  AS win_rate_pct
FROM hedge_journal
WHERE pair   = 'CBBTC/USDC'
  AND status = 'SHADOW_CLOSED';


-- ============================================================================
-- §5. DECOMPOSIÇÃO DO P&L — spread capturado vs funding recebido vs custos
--
-- Separa as três fontes de P&L para entender qual é o motor principal da estratégia:
--   a) Spread de entrada capturado (basis CEX perp − DEX spot)
--   b) Spread de saída residual (diferença ao fechar)
--   c) Funding acumulado (recebido como short BTC-USDT-SWAP)
--   d) Custos totais (gas entrada + gas saída)
-- ============================================================================
\echo ''
\echo '=== §5. DECOMPOSIÇÃO DO P&L (SHADOW_CLOSED) ==='

SELECT
    COUNT(*)                                                          AS qty,

    -- (a) Spread capturado na entrada (CEX perp > DEX spot)
    ROUND(AVG(
        (avg_fill_price - entry_dex_price) * size_base
    ), 4)                                                             AS spread_entrada_medio_usd,

    -- (b) Spread de saída — se DEX sobe e fecha acima da CEX, adiciona lucro
    --     DEX_BUY fecha com DEX_SELL: lucro saída = exit_dex_price - exit_cex_price
    ROUND(AVG(
        (exit_dex_price - exit_cex_price) * size_base
    ), 4)                                                             AS spread_saida_medio_usd,

    -- (c) Funding recebido pelo short PERP
    ROUND(AVG(accumulated_funding_fees), 4)                           AS funding_medio_usd,

    -- (d) Custos de gas (entrada + saída)
    ROUND(AVG(COALESCE(entry_gas_cost_usd, 0) + COALESCE(exit_gas_cost_usd, 0)), 4)
                                                                      AS gas_total_medio_usd,

    -- P&L calculado manualmente para cross-check com net_pnl_usd do bot
    ROUND(AVG(
          (avg_fill_price - entry_dex_price) * size_base
        + (exit_dex_price - exit_cex_price) * size_base
        + COALESCE(accumulated_funding_fees, 0)
        - COALESCE(entry_gas_cost_usd, 0)
        - COALESCE(exit_gas_cost_usd,  0)
    ), 4)                                                             AS pnl_calculado_usd,

    -- P&L registrado pelo bot (deve convergir com pnl_calculado_usd)
    ROUND(AVG(net_pnl_usd), 4)                                        AS net_pnl_bot_usd

FROM hedge_journal
WHERE pair   = 'CBBTC/USDC'
  AND status = 'SHADOW_CLOSED'
  AND entry_dex_price IS NOT NULL
  AND exit_dex_price  IS NOT NULL;


-- ============================================================================
-- §6. FUNDING RATE DOMINÂNCIA
--
-- Pergunta central: o funding acumulado cobre os custos quando o spread de
-- entrada é pequeno? Se funding/pnl_total > 60%, a estratégia é um carry trade.
-- ============================================================================
\echo ''
\echo '=== §6. FUNDING RATE COMO % DO P&L BRUTO ==='

SELECT
    COUNT(*)                                                              AS qty,
    ROUND(SUM(accumulated_funding_fees), 4)                               AS funding_total_usd,
    ROUND(SUM(net_pnl_usd), 4)                                            AS pnl_total_usd,
    ROUND(
        SUM(accumulated_funding_fees) * 100.0
        / NULLIF(SUM(net_pnl_usd), 0),
        1
    )                                                                     AS funding_pct_do_pnl,
    -- Classificação da estratégia:
    -- < 20%  → arbitragem de preço pura
    -- 20-60% → misto (arbitragem + carry)
    -- > 60%  → carry trade dominante
    CASE
        WHEN SUM(accumulated_funding_fees) * 100.0 / NULLIF(SUM(net_pnl_usd), 0) < 20  THEN 'ARBITRAGEM PURA'
        WHEN SUM(accumulated_funding_fees) * 100.0 / NULLIF(SUM(net_pnl_usd), 0) < 60  THEN 'MISTO (arb + carry)'
        ELSE                                                                                   'CARRY TRADE DOMINANTE'
    END                                                                   AS classificacao_estrategia
FROM hedge_journal
WHERE pair   = 'CBBTC/USDC'
  AND status = 'SHADOW_CLOSED'
  AND net_pnl_usd IS NOT NULL;


-- ============================================================================
-- §7. HOLD TIME — quanto tempo as posições ficam abertas
--
-- Carry trade saudável: posições fecham dentro de 1-4h (antes do próximo
-- período de funding de 8h da OKX). Posições > 8h pagam funding ao invés
-- de receber quando o mercado inverte.
-- ============================================================================
\echo ''
\echo '=== §7. DISTRIBUIÇÃO DE HOLD TIME (SHADOW_CLOSED) ==='

SELECT
    COUNT(*)                                                               AS qty,
    ROUND(AVG(EXTRACT(EPOCH FROM (resolved_at - created_at)) / 60), 1)    AS hold_medio_min,
    ROUND(MIN(EXTRACT(EPOCH FROM (resolved_at - created_at)) / 60), 1)    AS hold_min_min,
    ROUND(MAX(EXTRACT(EPOCH FROM (resolved_at - created_at)) / 60), 1)    AS hold_max_min,
    -- Distribuição por faixas
    COUNT(*) FILTER (WHERE resolved_at - created_at < INTERVAL '30 min')  AS abaixo_30min,
    COUNT(*) FILTER (WHERE resolved_at - created_at BETWEEN INTERVAL '30 min' AND INTERVAL '2 hours')
                                                                           AS entre_30min_2h,
    COUNT(*) FILTER (WHERE resolved_at - created_at BETWEEN INTERVAL '2 hours' AND INTERVAL '8 hours')
                                                                           AS entre_2h_8h,
    COUNT(*) FILTER (WHERE resolved_at - created_at > INTERVAL '8 hours') AS acima_8h
FROM hedge_journal
WHERE pair       = 'CBBTC/USDC'
  AND status     = 'SHADOW_CLOSED'
  AND resolved_at IS NOT NULL;


-- ============================================================================
-- §8. DETALHE POR POSIÇÃO — histórico completo (últimas 50)
-- ============================================================================
\echo ''
\echo '=== §8. HISTÓRICO DE POSIÇÕES (últimas 50) ==='

SELECT
    hj.id,
    hj.direction,
    hj.status,
    hj.size_base,
    ROUND(hj.entry_dex_price,   2)                                         AS dex_entrada,
    ROUND(hj.avg_fill_price,    2)                                         AS cex_entrada,
    ROUND(hj.exit_dex_price,    2)                                         AS dex_saida,
    ROUND(hj.exit_cex_price,    2)                                         AS cex_saida,
    -- Spread na entrada em %
    ROUND(
        (hj.avg_fill_price - hj.entry_dex_price) / NULLIF(hj.entry_dex_price, 0) * 100,
        4
    )                                                                       AS spread_entrada_pct,
    -- Spread na saída em % (positivo = DEX fechou acima da CEX = lucro adicional)
    ROUND(
        (hj.exit_dex_price - hj.exit_cex_price) / NULLIF(hj.exit_cex_price, 0) * 100,
        4
    )                                                                       AS spread_saida_pct,
    ROUND(hj.accumulated_funding_fees, 4)                                   AS funding_usd,
    ROUND(COALESCE(hj.entry_gas_cost_usd,0) + COALESCE(hj.exit_gas_cost_usd,0), 4)
                                                                            AS gas_total_usd,
    ROUND(hj.net_pnl_usd, 4)                                               AS net_pnl_usd,
    ROUND(
        EXTRACT(EPOCH FROM (hj.resolved_at - hj.created_at)) / 60,
        1
    )                                                                       AS hold_min,
    hj.created_at::timestamptz(0)                                          AS abertura,
    hj.resolved_at::timestamptz(0)                                         AS fechamento
FROM hedge_journal hj
WHERE hj.pair = 'CBBTC/USDC'
ORDER BY hj.created_at DESC
LIMIT 50;


-- ============================================================================
-- §9. POSIÇÕES ABERTAS AGORA — monitoramento ativo
-- ============================================================================
\echo ''
\echo '=== §9. POSIÇÕES SHADOW ABERTAS AGORA ==='

SELECT
    hj.id,
    hj.direction,
    hj.size_base,
    ROUND(hj.entry_dex_price, 2)                                           AS dex_entrada,
    ROUND(hj.avg_fill_price,  2)                                           AS cex_entrada,
    ROUND(
        (hj.avg_fill_price - hj.entry_dex_price) / NULLIF(hj.entry_dex_price, 0) * 100,
        4
    )                                                                       AS spread_entrada_pct,
    ROUND(COALESCE(hj.accumulated_funding_fees, 0), 4)                     AS funding_acumulado_usd,
    ROUND(
        EXTRACT(EPOCH FROM (NOW() - hj.created_at)) / 3600,
        2
    )                                                                       AS idade_horas,
    hj.created_at::timestamptz(0)                                          AS abertura
FROM hedge_journal hj
WHERE hj.pair   = 'CBBTC/USDC'
  AND hj.status IN ('SHADOW_OPEN', 'OPEN')
ORDER BY hj.created_at;


-- ============================================================================
-- §10. VIABILIDADE REAL — o spread cobre os custos sem o funding?
--
-- Se spread_entrada_medio_usd < gas_total_medio_usd + cex_fee estimada,
-- a estratégia DEPENDE do funding para ser lucrativa. É um carry trade puro.
-- ============================================================================
\echo ''
\echo '=== §10. VIABILIDADE SEM FUNDING ==='

SELECT
    COUNT(*)                                                            AS qty,
    -- Spread bruto capturado na entrada (antes de fees)
    ROUND(AVG((avg_fill_price - entry_dex_price) * size_base), 4)       AS spread_entrada_usd,
    -- Custos fixos estimados
    ROUND(AVG(COALESCE(entry_gas_cost_usd, 0) + COALESCE(exit_gas_cost_usd, 0)), 4)
                                                                        AS gas_usd,
    -- P&L sem funding (spread - gas, ignorando taxas pool/CEX embutidas no spread)
    ROUND(AVG(
          (avg_fill_price - entry_dex_price) * size_base
        + (exit_dex_price - exit_cex_price) * size_base
        - COALESCE(entry_gas_cost_usd, 0)
        - COALESCE(exit_gas_cost_usd,  0)
    ), 4)                                                               AS pnl_sem_funding_usd,
    -- P&L real com funding
    ROUND(AVG(net_pnl_usd), 4)                                          AS pnl_com_funding_usd,
    -- Diagnóstico
    CASE
        WHEN AVG(
              (avg_fill_price - entry_dex_price) * size_base
            + (exit_dex_price - exit_cex_price) * size_base
            - COALESCE(entry_gas_cost_usd, 0)
            - COALESCE(exit_gas_cost_usd,  0)
        ) > 0
        THEN 'VIAVEL SEM FUNDING — arbitragem de preco real'
        WHEN AVG(net_pnl_usd) > 0
        THEN 'DEPENDE DO FUNDING — carry trade (risco de inversao de taxa)'
        ELSE 'PREJUIZO MESMO COM FUNDING — revisar parametros'
    END                                                                 AS diagnostico
FROM hedge_journal
WHERE pair   = 'CBBTC/USDC'
  AND status = 'SHADOW_CLOSED'
  AND entry_dex_price IS NOT NULL
  AND exit_dex_price  IS NOT NULL;
