package com.uniswap.lab.core.event

/**
 * Disparado quando o número de posições PERP (reais + shadow) atingir
 * [maxConcurrentPerpPositions]. Listeners podem pausar feeds de entrada
 * (WebSocket unsubscribe, RPC polling) para economizar cota de infraestrutura.
 *
 * @param currentCount  Contagem atual de posições que satisfez o limite.
 * @param maxAllowed    Valor configurado de [maxConcurrentPerpPositions].
 */
data class MaxPositionsReachedEvent(
    val currentCount: Int,
    val maxAllowed:   Int,
)

/**
 * Disparado quando ao menos um slot de posição PERP é liberado
 * (após fechamento via ExitEngine ou shadow close).
 *
 * @param currentCount  Contagem de posições após a liberação.
 * @param maxAllowed    Valor configurado de [maxConcurrentPerpPositions].
 */
data class PositionSlotFreedEvent(
    val currentCount: Int,
    val maxAllowed:   Int,
)
