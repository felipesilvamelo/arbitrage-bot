package com.uniswap.lab.monitor

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Valida que o WalletStateFeed escopa a subscrição Transfer à carteira no próprio
 * eth_subscribe, evitando notificações globais que custariam RU desnecessariamente
 * no plano Developer do Chainstack.
 */
class WalletStateFeedSubscriptionTest {

    private val wallet          = "0x6660DEADBEEF00000000000000000000DEADBEEF"
    private val paddedWallet    = "0x000000000000000000000000" + wallet.removePrefix("0x").lowercase()
    private val usdcBase        = "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913"
    private val mapper          = ObjectMapper().registerKotlinModule()

    private val walletManager = mockk<WalletManager>(relaxed = true).also {
        every { it.walletAddress } returns wallet
    }
    private val pairConfig = mockk<PairConfigProvider>(relaxed = true).also {
        every { it.activePairs() } returns emptyList()
    }

    private val feed = WalletStateFeed(
        walletManager = walletManager,
        pairConfig    = pairConfig,
        rpcUrl        = "https://base-mainnet.invalid/rpc",
        wssEnabled    = false, // impede conexão real em @PostConstruct
    )

    @Test
    fun should_subscribe_with_wallet_topic_filter_when_connecting() {
        val (outbound, inbound) = feed.buildSubscribeMessages(paddedWallet, setOf(usdcBase))

        val outboundNode = mapper.readTree(outbound)
        val inboundNode  = mapper.readTree(inbound)

        val outboundTopics = outboundNode["params"][1]["topics"]
        val inboundTopics  = inboundNode["params"][1]["topics"]

        // Outbound (from=wallet): topics = [TRANSFER_HASH, paddedWallet, null]
        assertThat(outboundTopics[0].asText()).isEqualTo(WalletStateFeed.TRANSFER_EVENT_HASH)
        assertThat(outboundTopics[1].asText()).isEqualTo(paddedWallet)
        assertThat(outboundTopics[2].isNull).isTrue()

        // Inbound (to=wallet): topics = [TRANSFER_HASH, null, paddedWallet]
        assertThat(inboundTopics[0].asText()).isEqualTo(WalletStateFeed.TRANSFER_EVENT_HASH)
        assertThat(inboundTopics[1].isNull).isTrue()
        assertThat(inboundTopics[2].asText()).isEqualTo(paddedWallet)

        // IDs distintos para rastreamento das duas subscrições.
        assertThat(outboundNode["id"].asInt()).isEqualTo(1)
        assertThat(inboundNode["id"].asInt()).isEqualTo(2)
    }

    @Test
    fun should_ignore_transfer_notification_when_wallet_not_in_from_or_to() {
        val stranger1 = "0x000000000000000000000000" + "1".repeat(40)
        val stranger2 = "0x000000000000000000000000" + "2".repeat(40)

        val frame = """
            {
              "jsonrpc":"2.0",
              "method":"eth_subscription",
              "params":{
                "subscription":"0xabc",
                "result":{
                  "address":"$usdcBase",
                  "topics":["${WalletStateFeed.TRANSFER_EVENT_HASH}","$stranger1","$stranger2"]
                }
              }
            }
        """.trimIndent()

        feed.handleFrame(frame, paddedWallet)

        verify(exactly = 0) { walletManager.invalidateErc20BalanceCache(any(), any()) }
    }

    @Test
    fun should_invalidate_cache_when_transfer_inbound_to_wallet() {
        val sender = "0x000000000000000000000000" + "1".repeat(40)

        val frame = """
            {
              "jsonrpc":"2.0",
              "method":"eth_subscription",
              "params":{
                "subscription":"0xabc",
                "result":{
                  "address":"$usdcBase",
                  "topics":["${WalletStateFeed.TRANSFER_EVENT_HASH}","$sender","$paddedWallet"]
                }
              }
            }
        """.trimIndent()

        feed.handleFrame(frame, paddedWallet)

        verify(exactly = 1) { walletManager.invalidateErc20BalanceCache(usdcBase, wallet) }
    }

    @Test
    fun should_invalidate_cache_when_transfer_outbound_from_wallet() {
        val recipient = "0x000000000000000000000000" + "2".repeat(40)

        val frame = """
            {
              "jsonrpc":"2.0",
              "method":"eth_subscription",
              "params":{
                "subscription":"0xdef",
                "result":{
                  "address":"$usdcBase",
                  "topics":["${WalletStateFeed.TRANSFER_EVENT_HASH}","$paddedWallet","$recipient"]
                }
              }
            }
        """.trimIndent()

        feed.handleFrame(frame, paddedWallet)

        verify(exactly = 1) { walletManager.invalidateErc20BalanceCache(usdcBase, wallet) }
    }
}
