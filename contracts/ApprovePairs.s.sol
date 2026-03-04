// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

// =============================================================================
// ApprovePairs.s.sol — Foundry Script
//
// Aprova os 4 novos tokens base ao ArbitrageRouterV2 com allowance MAX_UINT256.
// Idempotente: pula tokens que já têm allowance suficiente.
//
// Requisito: Foundry instalado (https://getfoundry.sh)
//
// Uso:
//   forge script contracts/ApprovePairs.s.sol \
//     --rpc-url $BASE_RPC_URL \
//     --private-key $WALLET_PK \
//     --broadcast
//
// Dry-run (sem broadcast):
//   forge script contracts/ApprovePairs.s.sol --rpc-url $BASE_RPC_URL
// =============================================================================

interface IERC20 {
    function approve(address spender, uint256 amount) external returns (bool);
    function allowance(address owner, address spender) external view returns (uint256);
    function symbol() external view returns (string memory);
}

/// @dev Stub mínimo de Script para não exigir forge-std instalado.
///      Se quiser logs via console.log, adicione forge-std como dependência.
abstract contract Script {
    address internal constant VM_ADDRESS = 0x7109709ECfa91a80626fF3989D68f67F5b1DD12D;

    function startBroadcast() internal {
        (bool ok,) = VM_ADDRESS.call(abi.encodeWithSignature("startBroadcast()"));
        require(ok, "startBroadcast failed");
    }

    function stopBroadcast() internal {
        (bool ok,) = VM_ADDRESS.call(abi.encodeWithSignature("stopBroadcast()"));
        require(ok, "stopBroadcast failed");
    }

    function run() external virtual;
}

/// @title ApprovePairs
/// @notice Aprova cbBTC, UNI, MORPHO e ONDO ao ArbitrageRouterV2 na Base mainnet.
/// @dev Verificar endereços marcados com ⚠ em basescan.org antes de executar.
contract ApprovePairs is Script {

    // ── ArbitrageRouterV2 — Base mainnet ─────────────────────────────────────
    address constant ROUTER = 0x79e48210f10Cf3A83c3c0A6ee538719294f97287;

    // ── Tokens base — Base mainnet ────────────────────────────────────────────
    // ✅ = endereço verificado em basescan.org
    // ⚠  = endereço a confirmar antes de ativar o par

    /// @dev Coinbase Wrapped BTC — 8 decimais. ✅ verificado.
    address constant CBBTC  = 0xcbB7C0000aB88B473b1f5AFd9ef808440eed33Bf;

    /// @dev Uniswap governance token (bridgeado via OP Stack). ✅ verificado.
    address constant UNI    = 0xc3de830ea07524a0761646a6a4e4be0e114a3c83;

    /// @dev Morpho Protocol token (nativo em Base). ⚠ confirmar em basescan.org.
    address constant MORPHO = 0xBAa5CC21fd487B8Fcc2F632f8F4E3A9B8fC6b21B;

    /// @dev Ondo Finance token. ⚠ Este é o endereço Ethereum — confirmar versão Base.
    address constant ONDO   = 0xfAbA6f8e4a5E8Ab82F62fe7C39859FA577269BE3;

    // USDC já é aprovado pelo bot no startup — não incluso aqui.

    uint256 constant MAX_UINT256 = type(uint256).max;
    uint256 constant HALF_MAX    = type(uint256).max / 2;

    // ── Entry point ───────────────────────────────────────────────────────────

    function run() external override {
        startBroadcast();

        _approve(CBBTC,  "cbBTC");
        _approve(UNI,    "UNI");
        _approve(MORPHO, "MORPHO");
        _approve(ONDO,   "ONDO");

        stopBroadcast();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /// @notice Aprova [token] ao router com MAX_UINT256 se allowance atual for insuficiente.
    function _approve(address token, string memory /*name*/) internal {
        IERC20 erc20 = IERC20(token);

        uint256 current = erc20.allowance(msg.sender, ROUTER);
        if (current >= HALF_MAX) {
            // Allowance já suficiente — idempotente, não reenvia tx.
            return;
        }

        bool ok = erc20.approve(ROUTER, MAX_UINT256);
        require(ok, "approve() retornou false");
    }
}
