package com.uniswap.lab.domain.models

import java.math.BigDecimal

enum class CexDeficitType { QUOTE, BASE }

data class CexDeficitEvent(
    val requestingPair: String,
    val deficitType:    CexDeficitType,
    val deficitAmount:  BigDecimal,
    val baseSymbol:     String = "",
    val timestampMs:    Long = System.currentTimeMillis(),
)
