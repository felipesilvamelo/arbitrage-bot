package com.uniswap.lab.monitor

import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.config.PairConfigProvider
import io.reactivex.disposables.Disposable
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.web3j.abi.EventEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Event
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.EthFilter
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Value

/**
 * Escuta eventos da blockchain (Push) e destrói o cachê do WalletManager a cada movimentação financeira.
 * Isso permite que getErc20BalanceRaw() confie plenamente no cache em memória por até 90s,
 * parando de "spammar" o provedor RPC com balanceOf em todo ciclo ocioso do bot.
 */
@Service
class WalletStateFeed(
    private val web3j:         Web3j,
    private val walletManager: WalletManager,
    private val pairConfig:    PairConfigProvider,
    @Value("\${arbitrage.network.ws.enabled:true}")
    private val wssEnabled:    Boolean
) {
    private val log = LoggerFactory.getLogger(WalletStateFeed::class.java)

    companion object {
        val TRANSFER_EVENT = Event(
            "Transfer",
            listOf(
                object : TypeReference<Address>(true) {}, // indexed from
                object : TypeReference<Address>(true) {}, // indexed to
                object : TypeReference<Uint256>(false) {} // value
            )
        )
        val TRANSFER_EVENT_HASH = EventEncoder.encode(TRANSFER_EVENT)
    }

    private var subscription: Disposable? = null

    @PostConstruct
    fun start() {
        if (!wssEnabled) {
            log.warn("[WALLET-FEED] WSS desativado via propriedades. Carteira operará com Time-To-Live restrito (90s).")
            return
        }

        // Descobre todos os tokens ativos no momento
        val tokensToWatch = mutableSetOf(
            "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913".lowercase() // USDC Base
        )
        pairConfig.activePairs().forEach {
            tokensToWatch.add(it.baseToken.address.lowercase())
            tokensToWatch.add(it.quoteToken.address.lowercase())
        }

        log.info("[WALLET-FEED] Iniciando listener Web3 para {} ERC20s vinculados a {}", tokensToWatch.size, walletManager.walletAddress)

        val paddedWallet = "0x000000000000000000000000" + walletManager.walletAddress.removePrefix("0x").lowercase()

        // Filtrar apenas o evento `Transfer`.
        val filter = EthFilter(DefaultBlockParameterName.LATEST, DefaultBlockParameterName.LATEST, tokensToWatch.toList())
            .addSingleTopic(TRANSFER_EVENT_HASH)

        try {
            subscription = web3j.ethLogFlowable(filter).subscribe(
                { ethLog ->
                    // Verifica se fomos nós o Remetente (topics[1]) ou o Destinatário (topics[2]).
                    if (ethLog.topics.size >= 3) {
                        val from = ethLog.topics[1].lowercase()
                        val to   = ethLog.topics[2].lowercase()
                        
                        if (from == paddedWallet || to == paddedWallet) {
                            val tokenAddr = ethLog.address.lowercase()
                            log.info("[WALLET-FEED] Atividade na chain detectada (Transfer). Invalidando cache do saldo: {}", tokenAddr)
                            walletManager.invalidateErc20BalanceCache(tokenAddr, walletManager.walletAddress)
                        }
                    }
                },
                { error ->
                    log.error("[WALLET-FEED] Erro crítico no Flowable do RPC: {}", error.message)
                    // Num cenário de erro do WSS da web3j, nossa rede de segurança
                    // é o cache que de qualquer forma tem o TTL hard-limit de 90s.
                }
            )
        } catch (e: Exception) {
            log.error("[WALLET-FEED] Falha ao assinar events: {}", e.message)
        }
    }

    @PreDestroy
    fun stop() {
        subscription?.dispose()
        log.info("[WALLET-FEED] Listener desligado.")
    }
}
