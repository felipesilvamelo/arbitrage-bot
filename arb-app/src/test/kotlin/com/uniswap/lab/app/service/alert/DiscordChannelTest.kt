package com.uniswap.lab.app.service.alert

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DiscordChannelTest {

    private val discordChannel = DiscordChannel(
        isEnabled = true,
        webhookUrl = "http://localhost:8080/dummy",
    )

    @Test
    fun `should translate bold tags`() {
        val html = "<b>BOLD TEXT</b>"
        val expected = "**BOLD TEXT**"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate italic tags`() {
        val html = "<i>italic text</i>"
        val expected = "*italic text*"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate code tags`() {
        val html = "<code>0x123456</code>"
        val expected = "`0x123456`"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate pre tags`() {
        val html = "<pre>block</pre>"
        val expected = "```\nblock\n```"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate links`() {
        val html = "<a href='https://basescan.org/tx/123'>Ver no Basescan</a>"
        val expected = "[Ver no Basescan](https://basescan.org/tx/123)"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate double quote links`() {
        val html = "<a href=\"https://basescan.org/tx/123\">Ver no Basescan</a>"
        val expected = "[Ver no Basescan](https://basescan.org/tx/123)"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should decode html entities`() {
        val html = "<b>P&amp;L:</b> 1 &lt; 2 &gt; 0 &quot;ok&quot; &#39;x&#39;"
        val expected = "**P&L:** 1 < 2 > 0 \"ok\" 'x'"
        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }

    @Test
    fun `should translate complex messages`() {
        val html = """
            ✅ <b>TRADE CONFIRMADO</b>
            🕐 <i>12/12/2023 15:30:00</i>

            🔹 <b>Par/Direção:</b> ETH-USDC
            🔹 <b>Volume:</b> $1000.00

            ✅ <b>P&amp;L:</b> GANHO +$5.00

            <a href='https://basescan.org/tx/0xabc'>Ver no Basescan</a>
            <code>info</code>
        """.trimIndent()

        val expected = """
            ✅ **TRADE CONFIRMADO**
            🕐 *12/12/2023 15:30:00*

            🔹 **Par/Direção:** ETH-USDC
            🔹 **Volume:** $1000.00

            ✅ **P&L:** GANHO +$5.00

            [Ver no Basescan](https://basescan.org/tx/0xabc)
            `info`
        """.trimIndent()

        assertEquals(expected, discordChannel.translateHtmlToMarkdown(html))
    }
}
