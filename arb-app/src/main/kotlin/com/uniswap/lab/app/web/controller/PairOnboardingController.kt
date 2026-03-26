package com.uniswap.lab.app.web.controller

import com.uniswap.lab.app.web.dto.DomainErrorResponse
import com.uniswap.lab.app.web.dto.OnboardPairRequest
import com.uniswap.lab.app.web.dto.OnboardPairResponse
import com.uniswap.lab.core.onboarding.OnboardNewPairUseCase
import com.uniswap.lab.core.onboarding.OnboardPairCommand
import com.uniswap.lab.domain.exception.DomainException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

private val log = LoggerFactory.getLogger(PairOnboardingController::class.java)

/**
 * Endpoint de administração para onboarding automático de novos pares de arbitragem.
 *
 * Recebe o símbolo do token base, busca metadados on-chain e nas CEXs, cria o
 * [com.uniswap.lab.domain.models.PairConfig] no banco de dados com [enabled=false]
 * e retorna a configuração criada para revisão do operador.
 *
 * IMPORTANTE: O par é criado desabilitado. O administrador deve revisar a
 * configuração gerada (trade size, CEX candidates, pool fee) e habilitá-lo
 * manualmente após validação via GET /api/v1/sizing/{pairId}.
 *
 * Exemplo: POST /api/admin/pairs/onboard?symbol=LINK
 */
@RestController
@RequestMapping("/api/admin/pairs")
class PairOnboardingController(
    private val onboardNewPairUseCase: OnboardNewPairUseCase,
) {

    @PostMapping("/onboard")
    fun onboardPair(
        @RequestParam symbol: String,
    ): ResponseEntity<OnboardPairResponse> {
        val request = OnboardPairRequest(symbol = symbol.uppercase().trim())

        log.info("onboard.request symbol={}", request.symbol)

        val pair = onboardNewPairUseCase.execute(OnboardPairCommand(request.symbol))

        return ResponseEntity.status(HttpStatus.CREATED).body(
            OnboardPairResponse(
                pairId             = pair.id,
                baseToken          = pair.baseToken.symbol,
                poolFee            = pair.poolFee,
                cexExchanges       = pair.cexCandidates.map { it.exchangeId },
                primaryCexProductId = pair.cexTradingProductId,
                enabled            = pair.enabled,
                message            = "Par '${pair.id}' criado com sucesso. " +
                    "Revise a configuração e habilite via banco de dados após validar " +
                    "liquidez em GET /api/v1/sizing/${pair.id.replace("/", "%2F")}.",
            )
        )
    }

    @ExceptionHandler(DomainException::class)
    fun handleDomainException(ex: DomainException): ResponseEntity<DomainErrorResponse> {
        log.warn("onboard.domain_error message={}", ex.message)
        return ResponseEntity
            .status(HttpStatus.UNPROCESSABLE_ENTITY)
            .body(DomainErrorResponse(error = ex.message ?: "Erro de domínio desconhecido"))
    }
}
