#!/usr/bin/env bash
# =============================================================================
# approve-new-pairs.sh
#
# Aprova os 4 novos tokens base (cbBTC, UNI, MORPHO, ONDO) ao ArbitrageRouterV2
# na Base mainnet com allowance MAX_UINT256.
#
# Requisito: Foundry instalado (https://getfoundry.sh)
#   curl -L https://foundry.paradigm.xyz | bash && foundryup
#
# Uso:
#   chmod +x scripts/approve-new-pairs.sh
#   ./scripts/approve-new-pairs.sh
#
# Variáveis lidas do .env:
#   BASE_RPC_URL   — URL RPC da Base mainnet (https:// ou wss://)
#   WALLET_PK      — Chave privada da carteira DEX (hex sem prefixo 0x)
#   ROUTER_ADDRESS — (opcional) endereço do router; padrão: valor do application.yml
# =============================================================================

set -euo pipefail

# ── Carrega .env ──────────────────────────────────────────────────────────────
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
ENV_FILE="$ROOT_DIR/.env"

if [[ -f "$ENV_FILE" ]]; then
    set -a
    # shellcheck disable=SC1090
    source "$ENV_FILE"
    set +a
else
    echo "❌  Arquivo .env não encontrado em $ROOT_DIR"
    exit 1
fi

# ── Variáveis obrigatórias ────────────────────────────────────────────────────
RPC_URL="${BASE_RPC_URL:?BASE_RPC_URL não definido no .env}"
PRIVATE_KEY="${WALLET_PK:?WALLET_PK não definido no .env}"

# Endereço do router — lido do application.yml como fallback se não estiver no .env
ROUTER="${ROUTER_ADDRESS:-0x79e48210f10Cf3A83c3c0A6ee538719294f97287}"

MAX_UINT256="115792089237316195423570985008687907853269984665640564039457584007913129639935"

# ── Verifica dependência: cast ────────────────────────────────────────────────
if ! command -v cast &> /dev/null; then
    echo "❌  'cast' não encontrado. Instale Foundry: https://getfoundry.sh"
    exit 1
fi

# ── Tokens a aprovar (symbol → address) ──────────────────────────────────────
# cbBTC  ✅ verificado em basescan.org
# UNI    ✅ verificado em basescan.org
# MORPHO ⚠  verifique o endereço em basescan.org antes de executar
# ONDO   ⚠  verifique o endereço Base em basescan.org antes de executar

declare -A TOKENS
TOKENS["cbBTC"]="0xcbB7C0000aB88B473b1f5AFd9ef808440eed33Bf"
TOKENS["UNI"]="0xc3de830ea07524a0761646a6a4e4be0e114a3c83"
TOKENS["MORPHO"]="0xBAa5CC21fd487B8Fcc2F632f8F4E3A9B8fC6b21B"  # ⚠ confirmar
TOKENS["ONDO"]="0xfAbA6f8e4a5E8Ab82F62fe7C39859FA577269BE3"     # ⚠ confirmar versão Base

# ── Funções ───────────────────────────────────────────────────────────────────
get_allowance() {
    local token=$1
    local wallet
    wallet=$(cast wallet address --private-key "$PRIVATE_KEY" 2>/dev/null)
    cast call "$token" \
        "allowance(address,address)(uint256)" \
        "$wallet" "$ROUTER" \
        --rpc-url "$RPC_URL" 2>/dev/null || echo "0"
}

approve_token() {
    local name=$1
    local token=$2

    echo ""
    echo "── $name ($token) ──"

    local allowance
    allowance=$(get_allowance "$token")
    local half_max="57896044618658097711785492504343953926634992332820282019728792003956564819967"

    if [[ "$allowance" -ge "$half_max" ]] 2>/dev/null; then
        echo "   ✅ allowance já suficiente — pulando"
        return
    fi

    echo "   ⏳ Enviando approve(router, MAX_UINT256)..."
    local tx_hash
    tx_hash=$(cast send "$token" \
        "approve(address,uint256)" \
        "$ROUTER" "$MAX_UINT256" \
        --rpc-url "$RPC_URL" \
        --private-key "$PRIVATE_KEY" \
        --gas-limit 100000 \
        --json 2>/dev/null | python3 -c "import sys,json; print(json.load(sys.stdin).get('transactionHash',''))" 2>/dev/null || echo "")

    if [[ -z "$tx_hash" ]]; then
        echo "   ❌ Falha ao enviar transação (verifique saldo ETH para gas e endereço do token)"
        return 1
    fi

    echo "   📋 txHash: $tx_hash"

    # Aguarda confirmação
    local status
    status=$(cast receipt "$tx_hash" --rpc-url "$RPC_URL" --field status 2>/dev/null || echo "timeout")

    if [[ "$status" == "1" ]]; then
        echo "   ✅ $name aprovado com sucesso"
    elif [[ "$status" == "timeout" ]]; then
        echo "   ⚠  Timeout aguardando confirmação — verifique o txHash manualmente"
    else
        echo "   ❌ Transação reverteu (status=$status)"
        return 1
    fi
}

# ── Execução ──────────────────────────────────────────────────────────────────
echo "╔══════════════════════════════════════════════════════╗"
echo "║  approve-new-pairs.sh — Aprovação de Tokens         ║"
echo "╚══════════════════════════════════════════════════════╝"
echo ""
echo "Router  : $ROUTER"
echo "RPC     : ${RPC_URL:0:40}..."
WALLET_ADDR=$(cast wallet address --private-key "$PRIVATE_KEY" 2>/dev/null || echo "???")
echo "Carteira: $WALLET_ADDR"

approve_token "cbBTC"  "${TOKENS[cbBTC]}"
approve_token "UNI"    "${TOKENS[UNI]}"
approve_token "MORPHO" "${TOKENS[MORPHO]}"
approve_token "ONDO"   "${TOKENS[ONDO]}"

echo ""
echo "══════════════════════════════════════════════════════"
echo "Próximos passos:"
echo "  1. Verifique os endereços ⚠ em basescan.org"
echo "  2. Corrija addresses em application.yml se necessário"
echo "  3. Mude 'enabled: true' nos pares desejados"
echo "  4. Reinicie o bot: ./gradlew :arb-app:bootRun"
echo "══════════════════════════════════════════════════════"
