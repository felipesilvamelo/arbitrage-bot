package com.uniswap.lab.domain.models

/**
 * Modelo de execução na CEX para o hedge delta-neutro.
 *
 * - [SPOT]: Compra/venda física do token base. Requer saldo físico na corretora.
 * - [PERP]: Contrato perpétuo (swap). Usa apenas USDT como margem (1x cross leverage).
 *           Elimina a necessidade de manter altcoins na CEX — Unified Margin.
 *
 * Default: [SPOT] — comportamento anterior preservado para todos os pares existentes.
 * Para ativar PERP, configure `trade_type='PERP'` na tabela `pair_cex_configs`.
 */
enum class CexTradeType { SPOT, PERP }
