package com.uniswap.lab.app.service

import com.uniswap.lab.core.service.AlertNotifier
import com.uniswap.lab.domain.hedge.HedgeEntry
import com.uniswap.lab.domain.hedge.HedgeEntryId
import com.uniswap.lab.domain.hedge.HedgeRepository
import com.uniswap.lab.domain.models.CexPositionRisk
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PerpPositionSnapshot
import com.uniswap.lab.domain.models.TradeDirection
import com.uniswap.lab.domain.trade.CexPositionRepository
import com.uniswap.lab.domain.trade.CexSymbolResolver
import com.uniswap.lab.domain.trade.PerpPositionSnapshotRepository
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

class PerpPositionMonitoringServiceTest {

    private val hedgeRepo = mockk<HedgeRepository>()
    private val cexRepo = mockk<CexPositionRepository>()
    private val snapRepo = mockk<PerpPositionSnapshotRepository>(relaxed = true)
    private val alertNotifier = mockk<AlertNotifier>(relaxed = true)
    private val resolver = mockk<CexSymbolResolver>()

    private val warn = BigDecimal("0.20")
    private val crit = BigDecimal("0.10")
    private val throttleMs = 900_000L
    private val retentionDays = 14L

    private fun newService() = PerpPositionMonitoringService(
        hedgeRepository           = hedgeRepo,
        cexPositionRepository     = cexRepo,
        snapshotRepository        = snapRepo,
        alertNotifier             = alertNotifier,
        symbolResolver            = resolver,
        warnThreshold             = warn,
        criticalThreshold         = crit,
        alertThrottleMs           = throttleMs,
        retentionDays             = retentionDays,
    )

    private fun openHedge(
        id: UUID = UUID.randomUUID(),
        pair: String = "ETH/USDC",
        exchangeId: String = "BINANCE",
        funding: BigDecimal? = BigDecimal("0.50"),
        entryFee: BigDecimal? = BigDecimal("0.10"),
    ) = HedgeEntry(
        id                     = HedgeEntryId(id),
        pair                   = pair,
        clientOrderId          = "co",
        cexOrderId             = "x",
        direction              = TradeDirection.DEX_BUY,
        sizeBase               = BigDecimal.ONE,
        filled                 = true,
        filledSize             = BigDecimal.ONE,
        avgFillPrice           = BigDecimal("3000"),
        createdAt              = Instant.now(),
        resolvedAt             = Instant.now(),
        exchangeId             = exchangeId,
        tradeType              = CexTradeType.PERP,
        accumulatedFundingFees = funding,
        entryCexFeeUsd         = entryFee,
    )

    private fun cexPos(
        symbol: String = "ETHUSDT",
        exchangeId: String = "BINANCE",
        mark: BigDecimal = BigDecimal("3000"),
        liq: BigDecimal = BigDecimal("2700"),
        upl: BigDecimal = BigDecimal("5"),
        matchedHedgeId: String? = null,
    ) = CexPositionRisk(
        id               = "${exchangeId}_$symbol",
        exchangeId       = exchangeId,
        symbol           = symbol,
        positionAmt      = BigDecimal("-1"),
        entryPrice       = BigDecimal("3000"),
        markPrice        = mark,
        liquidationPrice = liq,
        unRealizedProfit = upl,
        leverage         = 5,
        isolatedMargin   = BigDecimal("100"),
        marginType       = "cross",
        updateTime       = 0L,
        matchedHedgeId   = matchedHedgeId,
    )

    @Test
    fun `should_writeSnapshotWithCorrectDerivatives_when_hedgeMatchesViaResolver`() {
        val hedge = openHedge()
        every { hedgeRepo.findAllOpen() } returns listOf(hedge)
        every { cexRepo.findAll() } returns listOf(cexPos())
        every { resolver.resolvePairId("BINANCE", "ETHUSDT") } returns "ETH/USDC"
        every { snapRepo.deleteOlderThan(any()) } returns 0
        val captured = slot<PerpPositionSnapshot>()
        every { snapRepo.save(capture(captured)) } answers { captured.captured }

        newService().snapshot()

        val s = captured.captured
        // |3000 - 2700| / 3000 = 0.1 (== critical → será CRITICAL)
        assertEquals(BigDecimal("0.100000"), s.liqBufferPct?.setScale(6, RoundingMode.HALF_UP))
        // estimatedNetPnl = 5 - 0.5 - 0.1 = 4.4
        val pnl = requireNotNull(s.estimatedNetPnlUsd)
        assertEquals(0, pnl.compareTo(BigDecimal("4.4")))
        // primeira amostra → velocity null
        assertNull(s.liqBufferVelocityPctMin)
    }

    @Test
    fun `should_emitCriticalAlert_when_bufferBelowCriticalThreshold`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns listOf(cexPos(mark = BigDecimal("3000"), liq = BigDecimal("2800")))
        every { resolver.resolvePairId(any(), any()) } returns "ETH/USDC"
        every { snapRepo.deleteOlderThan(any()) } returns 0
        every { snapRepo.save(any()) } answers { firstArg() }
        every { alertNotifier.sendOperationalAlert(any(), any(), any()) } just Runs

        newService().snapshot()

        // buffer = 200/3000 ≈ 0.0666 < 0.10 → CRITICAL
        verify(exactly = 1) { alertNotifier.sendOperationalAlert("CRITICAL", any(), any()) }
    }

    @Test
    fun `should_throttleWarningAlerts_when_consecutiveTicksWithinWindow`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns listOf(cexPos(mark = BigDecimal("3000"), liq = BigDecimal("2550")))
        every { resolver.resolvePairId(any(), any()) } returns "ETH/USDC"
        every { snapRepo.deleteOlderThan(any()) } returns 0
        every { snapRepo.save(any()) } answers { firstArg() }
        every { alertNotifier.sendOperationalAlert(any(), any(), any()) } just Runs

        // buffer = 450/3000 = 0.15 → entre crítico e warning → WARNING
        val svc = newService()
        svc.snapshot()
        svc.snapshot()
        svc.snapshot()

        verify(exactly = 1) { alertNotifier.sendOperationalAlert("WARNING", any(), any()) }
    }

    @Test
    fun `should_notThrottleCriticalAlerts_when_consecutiveTicks`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns listOf(cexPos(mark = BigDecimal("3000"), liq = BigDecimal("2800")))
        every { resolver.resolvePairId(any(), any()) } returns "ETH/USDC"
        every { snapRepo.deleteOlderThan(any()) } returns 0
        every { snapRepo.save(any()) } answers { firstArg() }
        every { alertNotifier.sendOperationalAlert(any(), any(), any()) } just Runs

        val svc = newService()
        svc.snapshot()
        svc.snapshot()

        verify(exactly = 2) { alertNotifier.sendOperationalAlert("CRITICAL", any(), any()) }
    }

    @Test
    fun `should_notAlert_when_bufferAboveWarningThreshold`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns listOf(cexPos(mark = BigDecimal("3000"), liq = BigDecimal("2000")))
        every { resolver.resolvePairId(any(), any()) } returns "ETH/USDC"
        every { snapRepo.deleteOlderThan(any()) } returns 0
        every { snapRepo.save(any()) } answers { firstArg() }

        newService().snapshot()

        // buffer = 1000/3000 ≈ 0.333 > 0.20 → nenhum alerta
        verify(exactly = 0) { alertNotifier.sendOperationalAlert(any(), any(), any()) }
    }

    @Test
    fun `should_skipHedge_when_noMatchingCexPosition`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns emptyList()
        every { resolver.resolvePairId(any(), any()) } returns null
        every { snapRepo.deleteOlderThan(any()) } returns 0

        newService().snapshot()

        verify(exactly = 0) { snapRepo.save(any()) }
        verify(exactly = 0) { alertNotifier.sendOperationalAlert(any(), any(), any()) }
    }

    @Test
    fun `should_ignoreSpotHedges_when_filteringForPerpMonitoring`() {
        val spot = openHedge().copy(tradeType = CexTradeType.SPOT)
        every { hedgeRepo.findAllOpen() } returns listOf(spot)
        every { snapRepo.deleteOlderThan(any()) } returns 0

        newService().snapshot()

        verify(exactly = 0) { cexRepo.findAll() }
        verify(exactly = 0) { snapRepo.save(any()) }
    }

    @Test
    fun `should_ignoreShadowHedges_when_filteringForPerpMonitoring`() {
        val shadow = openHedge().copy(status = com.uniswap.lab.domain.hedge.HedgeStatus.SHADOW_OPEN)
        every { hedgeRepo.findAllOpen() } returns listOf(shadow)
        every { snapRepo.deleteOlderThan(any()) } returns 0

        newService().snapshot()

        verify(exactly = 0) { cexRepo.findAll() }
        verify(exactly = 0) { snapRepo.save(any()) }
        verify(exactly = 0) { alertNotifier.sendOperationalAlert(any(), any(), any()) }
    }

    @Test
    fun `should_pruneOldSnapshots_onEachTick`() {
        every { hedgeRepo.findAllOpen() } returns listOf(openHedge())
        every { cexRepo.findAll() } returns listOf(cexPos(mark = BigDecimal("3000"), liq = BigDecimal("2000")))
        every { resolver.resolvePairId(any(), any()) } returns "ETH/USDC"
        every { snapRepo.save(any()) } answers { firstArg() }
        every { snapRepo.deleteOlderThan(any()) } returns 3

        newService().snapshot()

        verify(exactly = 1) { snapRepo.deleteOlderThan(any()) }
    }
}
