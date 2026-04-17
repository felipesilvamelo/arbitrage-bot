package com.uniswap.lab.core.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Configurações do Exit Engine via `arbitrage.exit.*` no application.yml.
 */
@Component
@ConfigurationProperties(prefix = "arbitrage.exit")
data class ExitEngineProperties(
    /** Liga/desliga o Exit Engine completamente. Default: true. */
    var enabled: Boolean = true,

    /**
     * Intervalo de verificação em ms. Default: 5000ms (5s).
     * fixedDelay: o próximo tick só começa após o atual terminar.
     */
    var checkIntervalMs: Long = 5_000L,
    /**
     * Habilita/Desabilita os limites de tempo rígidos (Soft/Hard Timeouts) do Exit Engine.
     * Se falso, ignora `softMaxPositionAgeMs` e `hardMaxPositionAgeMs`, garantindo
     * saídas exclusivamente via spread reverso lucrativo ou proteção dinâmica do Funding Rate.
     * Default: true (mantendo retrocompatibilidade).
     */
    var timeBasedTimeoutsEnabled: Boolean = true,

    /**
     * P&L mínimo esperado para acionar o fechamento em USD.
     * Deve cobrir ao menos o custo de gas da saída.
     */
    var minExitProfitUsd: BigDecimal = BigDecimal("0.50"),

    /**
     * Idade a partir da qual a posição entra em "Break-Even Mode" (Soft Timeout).
     * Neste modo, o bot tenta fechar a posição aceitando PNL >= $0.00 (Zero a zero).
     * Tempo recomendado para low-cap: 4 horas (14400000ms).
     */
    var softMaxPositionAgeMs: Long? = 14_400_000L,

    /**
     * Idade a partir da qual a posição expira e é liquidada a mercado (Hard Timeout),
     * independente do spread (para evitar risco temporal / liquidação da exchange).
     * Tempo recomendado para low-cap: 8 horas (28800000ms).
     * null = desabilitado.
     */
    var hardMaxPositionAgeMs: Long? = 28_800_000L,

    /**
     * Timeout para posições presas em CLOSING (ms).
     * Reverte para OPEN para nova tentativa de fechamento.
     * Default: 300s (5 min) — conservador para evitar double-close quando
     * a tx DEX foi minerada mas o receipt polling falhou (RPC instável).
     * Uma tx DEX pode levar até 75s (45s call + 30s receipt polling).
     */
    var staleClosingTimeoutMs: Long = 300_000L,

    /**
     * Limite de perda acumulada por sessão (desde o último restart) em USD.
     * Quando [sessionNetPnl] cair abaixo de -[dailyLossLimitUsd], todos os
     * ArbEngines entram em cooldown permanente (requer restart manual).
     * null = desabilitado (sem limite de perda). Default: null (desabilitado).
     *
     * Recomendação para produção: 2-5% do capital operacional.
     * Ex: $50_000 TVL → dailyLossLimitUsd = 1000.0
     */
    var dailyLossLimitUsd: BigDecimal? = null,

    /**
     * Número máximo de posições PERP abertas simultaneamente em todos os pares.
     * Ao atingir o limite, novos trades PERP são rejeitados até que posições
     * existentes sejam fechadas pelo ExitEngine.
     * Default: 5 — conservador para início de operação.
     */
    var maxConcurrentPerpPositions: Int = 5,

    /**
     * Limite de tolerância de perda com Funding Fees (PERP) como porcentagem nocional do tamanho da posição CEX.
     * Exemplo: 0.005 (0.5%). Se a posição tem tamanho nominal de USD 200, 
     * o botão de emergência (Abandono de Barco) é acionado quando os fees de funding superarem $1.
     * Protege contas baixas dinamicamente, abandonando trades engessados.
     * Default: 0.005 (0.5%)
     */
    var perpFundingGuardPct: BigDecimal = BigDecimal("0.005"),

    /**
     * Multiplicador do buffer de margem PERP aplicado sobre o nocional do trade.
     *
     * Para abrir uma posição PERP de $750, o bot exige `750 × perpMarginBufferMultiplier` em USDT
     * livres na carteira de Futuros. Com 1× leverage cross-margin e hedge delta-neutro,
     * o risco de liquidação é mínimo — 50% de buffer absorve gap de preço de até ~33%
     * (raro em delta-neutro) além de funding fees acumuladas.
     *
     * Histórico: o valor anterior era 2.0× (hardcoded), que travava o dobro do capital necessário
     * e limitava a capacidade de abertura de posições simultâneas.
     *
     * Variável de ambiente: PERP_MARGIN_BUFFER_MULTIPLIER=1.5
     * Default: 1.5 (50% de buffer sobre o nocional) — mínimo recomendado 1.2×
     * AVISO: valores abaixo de 1.2× podem expor a conta a liquidação em gap de preço.
     */
    var perpMarginBufferMultiplier: BigDecimal = BigDecimal("1.5"),
)
