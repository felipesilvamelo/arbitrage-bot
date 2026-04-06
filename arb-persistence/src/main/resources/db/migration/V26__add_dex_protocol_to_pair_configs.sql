-- ──────────────────────────────────────────────────────────────────────────────
-- Adiciona suporte a múltiplos protocolos DEX por par de arbitragem.
--
-- dex_protocol: identifica qual adapter DEX será usado para execução e
-- leitura de preço (UNISWAP_V4 | UNISWAP_V3).
--
-- Default UNISWAP_V4: retrocompatibilidade total — todos os pares existentes
-- continuam operando sem nenhuma alteração de comportamento.
--
-- Para ativar V3 em um par: UPDATE pair_configs SET dex_protocol = 'UNISWAP_V3'
-- WHERE id = '...'; — requer blockchain.uniswap-v3.enabled=true no application.yml.
-- ──────────────────────────────────────────────────────────────────────────────

ALTER TABLE pair_configs
    ADD COLUMN dex_protocol VARCHAR(20) NOT NULL DEFAULT 'UNISWAP_V4';

COMMENT ON COLUMN pair_configs.dex_protocol IS
    'Protocolo DEX da pool: UNISWAP_V4 (padrão) | UNISWAP_V3';
