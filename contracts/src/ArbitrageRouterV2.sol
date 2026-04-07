// SPDX-License-Identifier: MIT
pragma solidity ^0.8.26;

// =============================================================================
// ArbitrageRouterV2.sol
//
// Roteador customizado para execução de swaps delta-neutros via Uniswap V4.
//
// Implantado em: Base mainnet — 0x79e48210f10Cf3A83c3c0A6ee538719294f97287
// PoolManager:   Base mainnet — 0x498581ff718922c3f8e6a244956af099b2652b2b
//
// Fluxo de execução (padrão unlock/callback do V4):
//   1. Bot chama executeArbi(poolKey, swapParams)
//   2. executeArbi chama poolManager.unlock(encodedData)
//   3. PoolManager chama de volta unlockCallback(encodedData)
//   4. unlockCallback executa o swap e liquida os deltas de moeda
//   5. Bot recebe o output na carteira (msg.sender)
//
// Proteções delta-neutra:
//   - Apenas o owner (bot EOA) pode chamar executeArbi
//   - Funds rescue via withdrawERC20 / withdrawETH (apenas owner)
//   - unlockCallback só aceita chamada do PoolManager
// =============================================================================

// ─── Interfaces mínimas do Uniswap V4 ────────────────────────────────────────

type Currency is address;

library CurrencyLibrary {
    Currency internal constant NATIVE = Currency.wrap(address(0));

    function isNative(Currency currency) internal pure returns (bool) {
        return Currency.unwrap(currency) == address(0);
    }

    function toId(Currency currency) internal pure returns (uint256) {
        return uint256(uint160(Currency.unwrap(currency)));
    }
}

struct PoolKey {
    Currency currency0;
    Currency currency1;
    uint24   fee;
    int24    tickSpacing;
    address  hooks;
}

// BalanceDelta: amount0 nos bits superiores 128, amount1 nos inferiores 128
type BalanceDelta is int256;

library BalanceDeltaLibrary {
    function amount0(BalanceDelta delta) internal pure returns (int128) {
        return int128(int256(BalanceDelta.unwrap(delta)) >> 128);
    }
    function amount1(BalanceDelta delta) internal pure returns (int128) {
        return int128(BalanceDelta.unwrap(delta));
    }
}

interface IPoolManager {
    struct SwapParams {
        bool    zeroForOne;
        int256  amountSpecified;
        uint160 sqrtPriceLimitX96;
    }

    function unlock(bytes calldata data) external returns (bytes memory);

    function swap(
        PoolKey    memory key,
        SwapParams memory params,
        bytes      calldata hookData
    ) external returns (BalanceDelta);

    /// @notice Sincroniza o saldo interno do PoolManager para o token (pré-transferência)
    function sync(Currency currency) external;

    /// @notice Liquida dívida do chamador (após sync + transferência)
    function settle() external payable returns (uint256);

    /// @notice Retira crédito do PoolManager para o destinatário
    function take(Currency currency, address to, uint256 amount) external;
}

interface IUnlockCallback {
    function unlockCallback(bytes calldata data) external returns (bytes memory);
}

interface IERC20Minimal {
    function transfer(address to, uint256 amount) external returns (bool);
    function transferFrom(address from, address to, uint256 amount) external returns (bool);
    function balanceOf(address account) external view returns (uint256);
}

// ─── Contrato principal ───────────────────────────────────────────────────────

/**
 * @title  ArbitrageRouterV2
 * @notice Roteador de swap V4 para o bot de arbitragem delta-neutra.
 *         Executa exactIn em qualquer pool V4 da Base via padrão unlock/callback.
 * @dev    Apenas o owner (bot EOA) pode chamar executeArbi.
 *         Não mantém posições — todos os fundos são repassados ao owner após o swap.
 */
contract ArbitrageRouterV2 is IUnlockCallback {
    using CurrencyLibrary for Currency;
    using BalanceDeltaLibrary for BalanceDelta;

    // ── Estado ────────────────────────────────────────────────────────────────

    IPoolManager public immutable poolManager;
    address      public immutable owner;

    // ── Erros ─────────────────────────────────────────────────────────────────

    error SomenteOwner();
    error SomentePoolManager();
    error FalhaNaTransferencia();
    error ValorInsuficiente();

    // ── Construtor ────────────────────────────────────────────────────────────

    constructor(address _poolManager) {
        poolManager = IPoolManager(_poolManager);
        owner       = msg.sender;
    }

    // ── Modificadores ─────────────────────────────────────────────────────────

    modifier onlyOwner() {
        if (msg.sender != owner) revert SomenteOwner();
        _;
    }

    modifier onlyPoolManager() {
        if (msg.sender != address(poolManager)) revert SomentePoolManager();
        _;
    }

    // ── Entrada principal ─────────────────────────────────────────────────────

    /**
     * @notice Executa um swap exactIn na pool V4 especificada.
     *
     * @param key    PoolKey — identifica a pool (tokens, fee, tickSpacing, hooks)
     * @param params SwapParams — direção, amountSpecified (negativo = exactIn), sqrtPriceLimit
     *
     * @dev Para DEX_SELL de ETH nativo (zeroForOne=true, currency0=address(0)):
     *      o chamador deve enviar msg.value = |amountSpecified|.
     *      Para todos os outros casos: o chamador deve ter aprovado os tokens a este contrato.
     */
    function executeArbi(
        PoolKey    calldata key,
        IPoolManager.SwapParams calldata params
    ) external payable onlyOwner {
        poolManager.unlock(abi.encode(key, params, msg.sender, msg.value));
    }

    // ── Callback do PoolManager ───────────────────────────────────────────────

    /**
     * @notice Chamado pelo PoolManager durante unlock — executa o swap e liquida os deltas.
     * @dev    Somente o PoolManager pode chamar esta função.
     */
    function unlockCallback(bytes calldata data)
        external
        override
        onlyPoolManager
        returns (bytes memory)
    {
        (
            PoolKey memory key,
            IPoolManager.SwapParams memory params,
            address sender,
            uint256 ethValue
        ) = abi.decode(data, (PoolKey, IPoolManager.SwapParams, address, uint256));

        BalanceDelta delta = poolManager.swap(key, params, "");

        int128 delta0 = delta.amount0();
        int128 delta1 = delta.amount1();

        // Liquida dívida do chamador com o PoolManager (delta negativo = devemos ao PM)
        if (delta0 < 0) _settle(key.currency0, sender, uint128(-delta0), ethValue);
        if (delta1 < 0) _settle(key.currency1, sender, uint128(-delta1), 0);

        // Recebe crédito do PoolManager para o sender (delta positivo = PM nos deve)
        if (delta0 > 0) poolManager.take(key.currency0, sender, uint128(delta0));
        if (delta1 > 0) poolManager.take(key.currency1, sender, uint128(delta1));

        return "";
    }

    // ── Helpers internos ──────────────────────────────────────────────────────

    /**
     * @dev Liquida dívida de `amount` unidades da `currency` com o PoolManager.
     *      Para ETH nativo: usa msg.value encaminhado (ethValue).
     *      Para ERC-20: transferFrom do sender para o PoolManager.
     */
    function _settle(
        Currency currency,
        address  sender,
        uint128  amount,
        uint256  ethValue
    ) internal {
        poolManager.sync(currency);

        if (currency.isNative()) {
            if (ethValue < amount) revert ValorInsuficiente();
            poolManager.settle{value: amount}();
            // Devolve excesso de ETH ao sender
            uint256 excess = ethValue - amount;
            if (excess > 0) {
                (bool ok,) = sender.call{value: excess}("");
                if (!ok) revert FalhaNaTransferencia();
            }
        } else {
            bool ok = IERC20Minimal(Currency.unwrap(currency))
                .transferFrom(sender, address(poolManager), amount);
            if (!ok) revert FalhaNaTransferencia();
            poolManager.settle();
        }
    }

    // ── Rescue de fundos ──────────────────────────────────────────────────────

    /**
     * @notice Resgata tokens ERC-20 retidos neste contrato (apenas owner).
     * @param  token   Endereço do token ERC-20
     * @param  amount  Quantidade em unidades base do token
     */
    function withdrawERC20(address token, uint256 amount) external onlyOwner {
        bool ok = IERC20Minimal(token).transfer(owner, amount);
        if (!ok) revert FalhaNaTransferencia();
    }

    /**
     * @notice Resgata ETH retido neste contrato (apenas owner).
     */
    function withdrawETH() external onlyOwner {
        uint256 bal = address(this).balance;
        if (bal == 0) return;
        (bool ok,) = owner.call{value: bal}("");
        if (!ok) revert FalhaNaTransferencia();
    }

    // ── Receber ETH ───────────────────────────────────────────────────────────

    receive() external payable {}
}
