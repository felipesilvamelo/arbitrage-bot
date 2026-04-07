// SPDX-License-Identifier: MIT
pragma solidity ^0.8.26;

// =============================================================================
// ArbitrageRouterV2.t.sol — Testes de invariante do roteador V4
//
// Requer fork da Base mainnet via FOUNDRY_ETH_RPC_URL ou --fork-url.
//
// Execução:
//   forge test --fork-url $BASE_RPC_URL -v
// =============================================================================

import { Test }       from "forge-std/Test.sol";
import { console2 }   from "forge-std/console2.sol";

import { ArbitrageRouterV2, PoolKey, IPoolManager } from "../src/ArbitrageRouterV2.sol";

interface IERC20 {
    function approve(address, uint256) external returns (bool);
    function balanceOf(address) external view returns (uint256);
    function transfer(address, uint256) external returns (bool);
}

/// @title  ArbitrageRouterV2InvariantTest
/// @notice Testes de invariante do roteador — validados contra fork Base mainnet.
contract ArbitrageRouterV2InvariantTest is Test {

    // ── Endereços Base mainnet ────────────────────────────────────────────────
    address constant POOL_MANAGER = 0x498581ff718922c3f8e6a244956af099b2652b2b;
    address constant USDC         = 0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913;
    address constant WETH         = 0x4200000000000000000000000000000000000006;

    ArbitrageRouterV2 router;
    address           owner = makeAddr("owner");
    address           attacker = makeAddr("attacker");

    function setUp() public {
        vm.startPrank(owner);
        router = new ArbitrageRouterV2(POOL_MANAGER);
        vm.stopPrank();
    }

    // ── Invariante 1: owner correto ───────────────────────────────────────────

    function test_owner_correto_apos_deploy() public view {
        assertEq(router.owner(), owner);
    }

    // ── Invariante 2: poolManager imutável ───────────────────────────────────

    function test_poolManager_imutavel() public view {
        assertEq(address(router.poolManager()), POOL_MANAGER);
    }

    // ── Invariante 3: executeArbi rejeita non-owner ───────────────────────────

    function test_executeArbi_rejeita_non_owner() public {
        PoolKey memory key;
        IPoolManager.SwapParams memory params;

        vm.prank(attacker);
        vm.expectRevert(ArbitrageRouterV2.SomenteOwner.selector);
        router.executeArbi(key, params);
    }

    // ── Invariante 4: withdrawERC20 rejeita non-owner ────────────────────────

    function test_withdrawERC20_rejeita_non_owner() public {
        vm.prank(attacker);
        vm.expectRevert(ArbitrageRouterV2.SomenteOwner.selector);
        router.withdrawERC20(USDC, 1e6);
    }

    // ── Invariante 5: withdrawETH rejeita non-owner ───────────────────────────

    function test_withdrawETH_rejeita_non_owner() public {
        vm.prank(attacker);
        vm.expectRevert(ArbitrageRouterV2.SomenteOwner.selector);
        router.withdrawETH();
    }

    // ── Invariante 6: unlockCallback rejeita non-poolManager ─────────────────

    function test_unlockCallback_rejeita_non_poolManager() public {
        vm.prank(attacker);
        vm.expectRevert(ArbitrageRouterV2.SomentePoolManager.selector);
        router.unlockCallback("");
    }

    // ── Invariante 7: withdrawETH não reverte quando saldo zero ──────────────

    function test_withdrawETH_sem_saldo_nao_reverte() public {
        vm.prank(owner);
        router.withdrawETH(); // deve executar silenciosamente
    }

    // ── Invariante 8: withdrawERC20 resgata tokens retidos ───────────────────

    function test_withdrawERC20_resgata_tokens_retidos() public {
        // Deposita USDC diretamente no router (simula residuo pós-swap)
        deal(USDC, address(router), 1e6); // $1 USDC

        uint256 balanceBefore = IERC20(USDC).balanceOf(owner);

        vm.prank(owner);
        router.withdrawERC20(USDC, 1e6);

        uint256 balanceAfter = IERC20(USDC).balanceOf(owner);
        assertEq(balanceAfter - balanceBefore, 1e6);
    }

    // ── Invariante 9: withdrawETH resgata ETH retido ─────────────────────────

    function test_withdrawETH_resgata_eth_retido() public {
        // Deposita ETH diretamente no router
        vm.deal(address(router), 0.01 ether);

        uint256 balanceBefore = owner.balance;

        vm.prank(owner);
        router.withdrawETH();

        uint256 balanceAfter = owner.balance;
        assertEq(balanceAfter - balanceBefore, 0.01 ether);
    }

    // ── Invariante 10: selector executeArbi correto ───────────────────────────

    function test_selector_executeArbi_correto() public pure {
        // Selector esperado pelo bot (TransactionFactory.kt)
        bytes4 expected = bytes4(
            keccak256("executeArbi((address,address,uint24,int24,address),(bool,int256,uint160))")
        );
        bytes4 actual = ArbitrageRouterV2.executeArbi.selector;
        assertEq(actual, expected, "selector executeArbi diverge do esperado pelo bot");
    }
}
