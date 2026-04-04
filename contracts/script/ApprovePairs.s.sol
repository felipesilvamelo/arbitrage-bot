// SPDX-License-Identifier: MIT
pragma solidity ^0.8.26;

// =============================================================================
// ApprovePairs.s.sol — Foundry Script
//
// Aprova tokens base ao ArbitrageRouterV2 com allowance MAX_UINT256.
// Idempotente: pula tokens que já têm allowance suficiente.
//
// Requisito: Foundry instalado (https://getfoundry.sh)
//   forge install foundry-rs/forge-std --no-commit
//
// Uso (Base mainnet):
//   forge script script/ApprovePairs.s.sol \
//     --rpc-url $BASE_RPC_URL \
//     --private-key $WALLET_PK \
//     --broadcast
//
// Dry-run (sem broadcast):
//   forge script script/ApprovePairs.s.sol --rpc-url $BASE_RPC_URL
// =============================================================================

import { Script, console2 } from "forge-std/Script.sol";

interface IERC20 {
    function approve(address spender, uint256 amount) external returns (bool);
    function allowance(address owner, address spender) external view returns (uint256);
    function symbol() external view returns (string memory);
}

/// @title  ApprovePairs
/// @notice Aprova tokens ERC-20 ao ArbitrageRouterV2 (pernas DEX) na Base mainnet.
/// @dev    Execute após implantar um novo par — o bot exige allowance MAX_UINT256.
contract ApprovePairs is Script {

    // ── ArbitrageRouterV2 — Base mainnet ─────────────────────────────────────
    address constant ROUTER_V2 = 0x79e48210f10Cf3A83c3c0A6ee538719294f97287;

    // ── Tokens base — Base mainnet ────────────────────────────────────────────
    // ✅ = endereço verificado em basescan.org
    // ⚠  = endereço a confirmar antes de ativar o par

    /// @dev USD Coin (Circle) — 6 decimais. ✅
    address constant USDC   = 0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913;

    /// @dev Coinbase Wrapped BTC — 8 decimais. ✅
    address constant CBBTC  = 0xcbB7C0000aB88B473b1f5AFd9ef808440eed33Bf;

    /// @dev Chainlink token (bridgeado via CCIP). ✅
    address constant LINK   = 0x88Fb150BDc53A65fe94Dea0c9BA0a6dAf8C6e196;

    /// @dev Uniswap governance token (bridgeado via OP Stack). ✅
    address constant UNI    = 0xc3De830EA07524a0761646a6a4e4bE0e114A3C83;

    /// @dev Morpho Protocol token (nativo em Base). ⚠ confirmar em basescan.org.
    address constant MORPHO = 0xBAa5CC21fd487B8Fcc2F632f8F4E3A9B8fC6b21B;

    /// @dev Ondo Finance token. ⚠ Este é o endereço Ethereum — confirmar versão Base.
    address constant ONDO   = 0xfAbA6f8e4a5E8Ab82F62fe7C39859FA577269BE3;

    uint256 constant MAX_UINT256 = type(uint256).max;
    uint256 constant HALF_MAX    = type(uint256).max / 2;

    // ── Entry point ───────────────────────────────────────────────────────────

    function run() external {
        vm.startBroadcast();

        _approve(USDC,   "USDC");
        _approve(CBBTC,  "cbBTC");
        _approve(LINK,   "LINK");
        _approve(UNI,    "UNI");
        _approve(MORPHO, "MORPHO");
        _approve(ONDO,   "ONDO");

        vm.stopBroadcast();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /// @dev Aprova [token] ao RouterV2 com MAX_UINT256 se allowance atual for insuficiente.
    function _approve(address token, string memory name) internal {
        uint256 current = IERC20(token).allowance(msg.sender, ROUTER_V2);
        if (current >= HALF_MAX) {
            console2.log("[SKIP] %s — allowance ja suficiente (%s)", name, current);
            return;
        }
        console2.log("[APPROVE] %s -> RouterV2...", name);
        bool ok = IERC20(token).approve(ROUTER_V2, MAX_UINT256);
        require(ok, string.concat("approve() retornou false para ", name));
        console2.log("[OK] %s aprovado.", name);
    }
}
