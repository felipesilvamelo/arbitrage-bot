package com.uniswap.lab.app.web.controller

import com.uniswap.lab.core.service.TradingModeToggleService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Painel de controle REST para os kill-switches de trading SPOT/PERP.
 *
 * Todos os endpoints são de administração e devem ser protegidos por firewall
 * ou autenticação em produção.
 *
 * GET  /api/admin/trading-mode          → lê estado atual dos dois flags
 * POST /api/admin/trading-mode/spot?enabled=false → desativa SPOT
 * POST /api/admin/trading-mode/perp?enabled=false → desativa PERP
 */
@RestController
@RequestMapping("/api/admin/trading-mode")
class TradingModeAdminController(private val toggleService: TradingModeToggleService) {

    @GetMapping
    fun status(): Map<String, Boolean> = toggleService.status()

    @PostMapping("/spot")
    fun setSpot(@RequestParam enabled: Boolean): ResponseEntity<Map<String, Any>> {
        toggleService.setSpotEnabled(enabled)
        return ResponseEntity.ok(mapOf(
            "spotEnabled" to enabled,
            "message"     to "SPOT ${if (enabled) "habilitado" else "desabilitado"}",
        ))
    }

    @PostMapping("/perp")
    fun setPerp(@RequestParam enabled: Boolean): ResponseEntity<Map<String, Any>> {
        toggleService.setPerpEnabled(enabled)
        return ResponseEntity.ok(mapOf(
            "perpEnabled" to enabled,
            "message"     to "PERP ${if (enabled) "habilitado" else "desabilitado"}",
        ))
    }

    /**
     * Habilita ou desabilita a execução real de ordens (Shadow Mode).
     *
     * POST /api/admin/trading-mode/execution?enabled=false → Shadow Mode ON
     * POST /api/admin/trading-mode/execution?enabled=true  → Execução real ON
     *
     * Quando desabilitado, o motor avalia oportunidades e loga [SHADOW_MODE]
     * sem despachar nenhuma ordem para CEX ou blockchain.
     */
    @PostMapping("/execution")
    fun setExecution(@RequestParam enabled: Boolean): ResponseEntity<Map<String, Any>> {
        toggleService.setExecutionEnabled(enabled)
        return ResponseEntity.ok(mapOf(
            "executionEnabled" to enabled,
            "message"          to if (enabled) "Execução real HABILITADA (modo live)"
                                  else "Execução DESABILITADA (shadow mode ativo)",
        ))
    }
}
