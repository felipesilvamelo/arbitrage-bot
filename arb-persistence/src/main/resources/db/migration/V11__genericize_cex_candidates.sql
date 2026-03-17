-- V11: Modelo genérico de exchanges CEX por par.
--
-- Substitui a assimetria implícita "OKX primária + exchange secundária opcional"
-- por uma tabela de join simétrica: pair_cex_configs.
--
-- Cada par pode ter N exchanges candidatas — todas com igual prioridade.
-- O CexRouter seleciona a melhor a cada ciclo com base no bid/ask real.
-- O único requisito operacional é ao menos uma exchange ativa por par.
--
-- As colunas legadas (cex_trading_product_id, cex_secondary_exchange,
-- cex_secondary_product_id) são mantidas na tabela pair_configs para rollback seguro
-- e serão removidas em migration futura.

CREATE TABLE pair_cex_configs (
    pair_id     VARCHAR(20) NOT NULL REFERENCES pair_configs(id),
    exchange_id VARCHAR(20) NOT NULL,
    product_id  VARCHAR(30) NOT NULL,
    PRIMARY KEY (pair_id, exchange_id)
);

-- Migra todos os pares existentes: OKX era o padrão implícito via cex_trading_product_id.
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
SELECT id, 'OKX', cex_trading_product_id
FROM pair_configs;

-- Migra candidatos que já tinham exchange secundária configurada (ex: UNI/USDC → Binance).
INSERT INTO pair_cex_configs (pair_id, exchange_id, product_id)
SELECT id, cex_secondary_exchange, cex_secondary_product_id
FROM pair_configs
WHERE cex_secondary_exchange IS NOT NULL
  AND cex_secondary_product_id IS NOT NULL;
