package com.uniswap.lab.core.onboarding

import com.uniswap.lab.domain.exception.DomainException
import com.uniswap.lab.domain.models.CexExchangeConfig
import com.uniswap.lab.domain.models.CexTradeType
import com.uniswap.lab.domain.models.PairConfig
import com.uniswap.lab.domain.models.TokenDescriptor
import com.uniswap.lab.domain.onboarding.CexDiscoveryPort
import com.uniswap.lab.domain.onboarding.CexDiscoveryResult
import com.uniswap.lab.domain.onboarding.PairConfigPersistencePort
import com.uniswap.lab.domain.onboarding.TokenMetadata
import com.uniswap.lab.domain.onboarding.TokenMetadataPort
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import java.math.BigDecimal

/**
 * Testes de invariantes do use case [OnboardNewPairUseCase].
 *
 * Garante que:
 *  - O par é criado desabilitado (enabled=false) — invariante de segurança.
 *  - Token ilíquido/não encontrado lança DomainException antes de qualquer escrita.
 *  - Ausência de suporte CEX lança DomainException antes de qualquer escrita.
 *
 * Zero I/O real: todos os ports são mockados via MockK.
 */
class OnboardNewPairUseCaseTest {

    private val tokenMetadataPort  = mockk<TokenMetadataPort>()
    private val cexDiscoveryPort   = mockk<CexDiscoveryPort>()
    private val persistencePort    = mockk<PairConfigPersistencePort>()
    private val eventPublisher     = mockk<ApplicationEventPublisher>()

    private lateinit var useCase: OnboardNewPairUseCase

    @BeforeEach
    fun setUp() {
        justRun { eventPublisher.publishEvent(any()) }
        useCase = OnboardNewPairUseCase(tokenMetadataPort, cexDiscoveryPort, persistencePort, eventPublisher)
    }

    // ── Cenário 1: Happy Path ──────────────────────────────────────────────────

    @Test
    fun should_onboardPair_when_tokenAndCexDataAreFound() {
        // ── Arrange ──
        val linkMetadata = TokenMetadata(
            symbol       = "LINK",
            address      = "0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196",
            decimals     = 18,
            poolFee      = 3000,
            poolTickSpacing = 60,
        )
        val cexCandidates = listOf(
            CexExchangeConfig(exchangeId = "OKX",     productId = "LINK-USDT"),
            CexExchangeConfig(exchangeId = "BINANCE", productId = "LINKUSDT"),
        )
        val savedConfig = buildExpectedPairConfig(linkMetadata, cexCandidates)

        every { tokenMetadataPort.fetchTokenMetadata("LINK") } returns linkMetadata
        every { cexDiscoveryPort.discoverCexCandidates("LINK") } returns CexDiscoveryResult(cexCandidates)
        every { persistencePort.save(any()) } returns savedConfig

        // ── Act ──
        val result = useCase.execute(OnboardPairCommand("LINK"))

        // ── Assert ──
        assertThat(result.id).isEqualTo("LINK/USDC")
        assertThat(result.baseToken.symbol).isEqualTo("LINK")
        assertThat(result.baseToken.address).isEqualTo("0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196")
        assertThat(result.baseToken.decimals).isEqualTo(18)
        assertThat(result.poolFee).isEqualTo(3000)
        assertThat(result.poolTickSpacing).isEqualTo(60)
        assertThat(result.cexCandidates).hasSize(2)
        assertThat(result.cexCandidates.map { it.exchangeId }).containsExactly("OKX", "BINANCE")

        // Invariante crítica: par criado SEMPRE desabilitado
        assertThat(result.enabled)
            .describedAs("Par deve ser criado com enabled=false — administrador habilita manualmente")
            .isFalse()

        // Garante que persistência foi chamada exatamente uma vez com o par correto
        val capturedSlot = slot<PairConfig>()
        verify(exactly = 1) { persistencePort.save(capture(capturedSlot)) }
        assertThat(capturedSlot.captured.id).isEqualTo("LINK/USDC")
        assertThat(capturedSlot.captured.enabled).isFalse()
    }

    // ── Cenário 2: Token ilíquido ou não encontrado ────────────────────────────

    @Test
    fun should_throwDomainException_when_tokenIsIlliquidOrNotFound() {
        // ── Arrange ──
        every { tokenMetadataPort.fetchTokenMetadata("SCAM") } returns null

        // ── Act + Assert ──
        assertThatThrownBy { useCase.execute(OnboardPairCommand("SCAM")) }
            .isInstanceOf(DomainException::class.java)
            .hasMessageContaining("SCAM")
            .hasMessageContaining("não encontrado")

        // Garante que CEX e persistência NUNCA são chamados quando token falha
        verify(exactly = 0) { cexDiscoveryPort.discoverCexCandidates(any()) }
        verify(exactly = 0) { persistencePort.save(any()) }
    }

    // ── Cenário 3: Nenhuma CEX suporta o token ─────────────────────────────────

    @Test
    fun should_throwDomainException_when_noCexSupportsToken() {
        // ── Arrange ──
        val knownMetadata = TokenMetadata(
            symbol          = "OBSCURE",
            address         = "0xDeAdBeEf0000000000000000000000000000000",
            decimals        = 18,
            poolFee         = 10000,
            poolTickSpacing = 200,
        )
        every { tokenMetadataPort.fetchTokenMetadata("OBSCURE") } returns knownMetadata
        every { cexDiscoveryPort.discoverCexCandidates("OBSCURE") } returns CexDiscoveryResult(emptyList())

        // ── Act + Assert ──
        assertThatThrownBy { useCase.execute(OnboardPairCommand("OBSCURE")) }
            .isInstanceOf(DomainException::class.java)
            .hasMessageContaining("OBSCURE")
            .hasMessageContaining("CEX")

        // Garante que persistência NUNCA é chamada quando não há suporte CEX
        verify(exactly = 0) { persistencePort.save(any()) }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun buildExpectedPairConfig(
        metadata: TokenMetadata,
        candidates: List<CexExchangeConfig>,
    ) = PairConfig(
        id                    = "${metadata.symbol}/USDC",
        baseToken             = TokenDescriptor(metadata.symbol, metadata.address, metadata.decimals),
        quoteToken            = TokenDescriptor("USDC", "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913", 6),
        poolFee               = metadata.poolFee,
        poolTickSpacing       = metadata.poolTickSpacing,
        hooksAddress          = "0x0000000000000000000000000000000000000000",
        cexTradingProductId   = candidates.first().productId,
        cexPriceFeedProductId = candidates.first().productId,
        gasReserveEth         = BigDecimal("0.010"),
        minQuoteToBuy         = BigDecimal("10.00"),
        minCexQuoteReserve    = BigDecimal("20.00"),
        minCexBaseReserve     = BigDecimal("0.10"),
        tickIntervalMs        = 2_000L,
        cexCandidates         = candidates,
        enabled               = false,
    )
}
