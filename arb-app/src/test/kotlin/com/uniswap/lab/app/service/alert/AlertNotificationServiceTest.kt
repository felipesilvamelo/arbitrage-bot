package com.uniswap.lab.app.service.alert

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class AlertNotificationServiceTest {

    private val builder = mockk<AlertMessageBuilder>()
    private val enabledChannel = mockk<AlertChannel>(relaxed = true).apply {
        every { isEnabled } returns true
        every { channelName } returns "Enabled"
    }
    private val disabledChannel = mockk<AlertChannel>(relaxed = true).apply {
        every { isEnabled } returns false
        every { channelName } returns "Disabled"
    }
    private val failingChannel = mockk<AlertChannel>().apply {
        every { isEnabled } returns true
        every { channelName } returns "Failing"
        every { send(any()) } throws RuntimeException("boom")
    }

    @Test
    fun `should_dispatchToEnabledChannelsOnly_when_sendingTradeNotification`() {
        every { builder.buildTradeMessage(any(), any(), any(), any(), any(), any(), any(), any()) } returns "MSG"

        val service = AlertNotificationService(builder, listOf(enabledChannel, disabledChannel))

        service.sendTradeNotification(
            side     = "HEDGE_SUCCESS[ETH-USDC/BUY]",
            amount   = BigDecimal.TEN,
            deltaUsd = BigDecimal.ONE,
            totalUsd = BigDecimal.TEN,
            txHash   = "0xabc",
        )

        verify(exactly = 1) { enabledChannel.send("MSG") }
        verify(exactly = 0) { disabledChannel.send(any()) }
    }

    @Test
    fun `should_isolateChannelFailure_when_oneChannelThrows`() {
        every { builder.buildTradeMessage(any(), any(), any(), any(), any(), any(), any(), any()) } returns "MSG"

        val service = AlertNotificationService(builder, listOf(failingChannel, enabledChannel))

        service.sendTradeNotification(
            side     = "HEDGE_SUCCESS[ETH-USDC/BUY]",
            amount   = BigDecimal.TEN,
            deltaUsd = BigDecimal.ONE,
            totalUsd = BigDecimal.TEN,
            txHash   = "0xabc",
        )

        verify(exactly = 1) { enabledChannel.send("MSG") }
    }

    @Test
    fun `should_skipBuild_when_noChannelIsEnabled`() {
        val service = AlertNotificationService(builder, listOf(disabledChannel))

        service.sendOperationalAlert("WARNING", "t", "b")

        verify(exactly = 0) { builder.buildOperationalMessage(any(), any(), any()) }
        verify(exactly = 0) { disabledChannel.send(any()) }
    }

    @Test
    fun `should_dispatchOperationalAlertToEnabledChannels`() {
        every { builder.buildOperationalMessage("CRITICAL", "title", "body") } returns "OPS"

        val service = AlertNotificationService(builder, listOf(enabledChannel, failingChannel))

        service.sendOperationalAlert("CRITICAL", "title", "body")

        verify(exactly = 1) { enabledChannel.send("OPS") }
        verify(exactly = 1) { failingChannel.send("OPS") }
    }
}
