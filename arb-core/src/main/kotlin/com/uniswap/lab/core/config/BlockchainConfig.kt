package com.uniswap.lab.core.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OkxTradeClient
import com.uniswap.lab.core.blockchain.GasPriceOracle
import com.uniswap.lab.core.blockchain.NonceManager
import com.uniswap.lab.core.blockchain.WalletManager
import com.uniswap.lab.core.execution.UniswapV3DexAdapter
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Primary
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import java.util.concurrent.TimeUnit

@Configuration
@EnableConfigurationProperties(UniswapV3Properties::class)
class BlockchainConfig {

    @Value("\${blockchain.rpc-url:}")
    private lateinit var rpcUrl: String

    @Value("\${blockchain.dispatch-rpc-url:}")
    private lateinit var dispatchRpcUrl: String

    @Value("\${blockchain.private-key}")
    private lateinit var privateKey: String

    @Value("\${blockchain.router-address}")
    private lateinit var routerV2Address: String

    @Value("\${okx.api-key:}")
    private lateinit var okxApiKey: String

    @Value("\${okx.secret-key:}")
    private lateinit var okxSecretKey: String

    @Value("\${okx.passphrase:}")
    private lateinit var okxPassphrase: String

    private val log = LoggerFactory.getLogger(BlockchainConfig::class.java)

    @Bean
    fun routerV2Address(): String = routerV2Address

    @Bean
    @Primary
    fun cexTradeClient(objectMapper: ObjectMapper): CexTradeClient {
        // O bot opera exclusivamente em modo hedge (CEX/DEX dual-leg).
        // Credenciais da OKX são obrigatórias — sem elas não há perna CEX.
        require(okxApiKey.isNotBlank()) {
            "okx.api-key não configurado. Defina OKX_API_KEY no .env"
        }
        require(okxSecretKey.isNotBlank()) {
            "okx.secret-key não configurado. Defina OKX_SECRET_KEY no .env"
        }
        require(okxPassphrase.isNotBlank()) {
            "okx.passphrase não configurado. Defina OKX_PASSPHRASE no .env"
        }
        log.info("[CEX] Inicializando OkxTradeClient (apiKey={}...)", okxApiKey.take(8))
        return OkxTradeClient(okxApiKey, okxSecretKey, okxPassphrase, objectMapper)
    }

    @Bean
    fun web3j(): Web3j {
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)  // timeout global por chamada RPC — protege contra penduramento
            .build()
        val web3j = Web3j.build(HttpService(rpcUrl, httpClient))

        try {
            val chainId = web3j.ethChainId().send().chainId
            log.info("[NET] Conectado ao RPC (leitura): {} | Chain ID: {}", rpcUrl, chainId)
        } catch (e: Exception) {
            log.error("[NET] Falha ao consultar Chain ID no RPC: {} — {}", rpcUrl, e.message)
        }

        return web3j
    }

    @Bean
    fun dispatchWeb3j(): Web3j {
        // Usa rpcUrl base se dispatchRpcUrl for vazio
        val targetUrl = if (dispatchRpcUrl.isNotBlank()) dispatchRpcUrl else rpcUrl
        
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // Timeout de 45s a 60s é mais tolerante para provedores de Flashbots/MEV
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
            
        val dispatchWeb3j = Web3j.build(HttpService(targetUrl, httpClient))
        
        try {
            val chainId = dispatchWeb3j.ethChainId().send().chainId
            val tipo = if (targetUrl == rpcUrl) "público" else "privado (MEV-Protect)"
            log.info("[NET] Conectado ao RPC de Dispatch ({}): {} | Chain ID: {}", tipo, targetUrl, chainId)
        } catch (e: Exception) {
            log.error("[NET] Falha ao conectar no RPC de Dispatch: {} — {}", targetUrl, e.message)
        }
        
        return dispatchWeb3j
    }

    @Bean
    fun credentials(): Credentials {
        val creds = Credentials.create(privateKey)
        log.info("[AUTH] Iniciando bot com a carteira: {}", creds.address)
        return creds
    }

    /**
     * Adapter Uniswap V3 — criado APENAS quando blockchain.uniswap-v3.enabled=true.
     *
     * Quando false (padrão): bean não existe, zero overhead.
     * O [com.uniswap.lab.core.execution.DexAdapterRegistry] automaticamente o registra
     * ao receber a lista de beans [com.uniswap.lab.domain.dex.DexSwapPort].
     *
     * Pares com dex_protocol='UNISWAP_V3' e enabled=true sem este bean causam
     * falha de startup via DexAdapterRegistry.forPair() com mensagem clara.
     */
    @Bean
    @ConditionalOnProperty("blockchain.uniswap-v3.enabled", havingValue = "true")
    fun uniswapV3DexAdapter(
        web3j:          Web3j,
        @Qualifier("dispatchWeb3j") dispatchWeb3j: Web3j,
        credentials:    Credentials,
        defaults:       ArbitrageDefaults,
        wallet:         WalletManager,
        gasPriceOracle: GasPriceOracle,
        nonceManager:   NonceManager,
        v3Props:        UniswapV3Properties,
        @Value("\${blockchain.receipt-poll-max-attempts:15}") receiptMaxAttempts: Int,
    ): UniswapV3DexAdapter {
        log.info(
            "[DEX] UniswapV3DexAdapter ativado — router={} factory={}",
            v3Props.routerAddress, v3Props.factoryAddress,
        )
        return UniswapV3DexAdapter(
            web3j               = web3j,
            dispatchWeb3j       = dispatchWeb3j,
            credentials         = credentials,
            defaults            = defaults,
            routerAddress       = v3Props.routerAddress,
            factoryAddress      = v3Props.factoryAddress,
            wallet              = wallet,
            gasPriceOracle      = gasPriceOracle,
            nonceManager        = nonceManager,
            receiptMaxAttempts  = receiptMaxAttempts,
        )
    }
}
