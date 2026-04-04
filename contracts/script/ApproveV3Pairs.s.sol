// SPDX-License-Identifier: MIT
pragma solidity ^0.8.26;

// =============================================================================
// ApproveV3Pairs.s.sol — Foundry Script
//
// Aprova tokens ao Uniswap V3 SwapRouter02 com allowance MAX_UINT256.
// Necessário para pares com dex_protocol = 'UNISWAP_V3'.
//
// O bot faz estas aprovações automaticamente no startup (via WalletManager),
// mas este script permite fazê-las manualmente antes de habilitar o V3 pela
// primeira vez, ou para verificar/resetar allowances em caso de problema.
//
// Uso (Base mainnet):
//   forge script script/ApproveV3Pairs.s.sol \
//     --rpc-url $BASE_RPC_URL \
//     --private-key $WALLET_PK \
//     --broadcast
//
// Dry-run (sem broadcast):
//   forge script script/ApproveV3Pairs.s.sol --rpc-url $BASE_RPC_URL
// =============================================================================

import { Script, console2 } from "forge-std/Script.sol";

interface IERC20 {
    function approve(address spender, uint256 amount) external returns (bool);
    function allowance(address owner, address spender) external view returns (uint256);
}

/// @title  ApproveV3Pairs
/// @notice Aprova tokens ERC-20 ao Uniswap V3 SwapRouter02 na Base mainnet.
/// @dev    Necessário para DEX_BUY (USDC) e DEX_SELL (base token) em pares V3.
///         Pares V3 ativos: LINK/USDC, UNI/USDC (e futuros pares configurados).
contract ApproveV3Pairs is Script {

    // ── Uniswap V3 SwapRouter02 — Base mainnet ────────────────────────────────
    /// @dev Contrato oficial Uniswap V3 SwapRouter02 na Base (chainId 8453).
    ///      Não confundir com o SwapRouter original (sem deadline no struct).
    address constant SWAP_ROUTER_02 = 0x2626664c2603336E57B271c5C0b26F421741e481;

    // ── Tokens — Base mainnet ─────────────────────────────────────────────────

    /// @dev USD Coin (Circle) — 6 decimais. ✅ Necessário para DEX_BUY em todos os pares V3.
    address constant USDC = 0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913;

    /// @dev Chainlink token (bridgeado via CCIP) — 18 decimais. ✅ Par LINK/USDC V3.
    address constant LINK = 0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196;

    /// @dev Uniswap governance token (bridgeado via OP Stack) — 18 decimais. ✅ Par UNI/USDC V3.
    address constant UNI  = 0xc3De830EA07524a0761646a6a4e4bE0e114A3C83;

    uint256 constant MAX_UINT256 = type(uint256).max;
    uint256 constant HALF_MAX    = type(uint256).max / 2;

    // ── Entry point ───────────────────────────────────────────────────────────

    function run() external {
        vm.startBroadcast();

        // USDC: necessário para DEX_BUY (exactIn de USDC → base token)
        _approve(USDC, "USDC");

        // Base tokens: necessários para DEX_SELL (exactIn de base token → USDC)
        _approve(LINK, "LINK");
        _approve(UNI,  "UNI");

        vm.stopBroadcast();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    function _approve(address token, string memory name) internal {
        uint256 current = IERC20(token).allowance(msg.sender, SWAP_ROUTER_02);
        if (current >= HALF_MAX) {
            console2.log("[SKIP] %s -> SwapRouter02 — allowance ja suficiente", name);
            return;
        }
        console2.log("[APPROVE] %s -> SwapRouter02...", name);
        bool ok = IERC20(token).approve(SWAP_ROUTER_02, MAX_UINT256);
        require(ok, string.concat("approve() retornou false para ", name));
        console2.log("[OK] %s aprovado.", name);
    }
}
