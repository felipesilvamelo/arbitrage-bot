package com.uniswap.lab.app.service.alert

interface AlertChannel {
    val channelName: String
    val isEnabled: Boolean

    fun send(formattedMessage: String)
}
