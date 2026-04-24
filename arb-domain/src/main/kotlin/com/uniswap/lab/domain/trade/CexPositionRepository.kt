package com.uniswap.lab.domain.trade

import com.uniswap.lab.domain.models.CexPositionRisk

interface CexPositionRepository {
    fun saveAll(positions: List<CexPositionRisk>)
    fun deleteMissingSymbols(exchangeId: String, activeSymbols: List<String>)
}
