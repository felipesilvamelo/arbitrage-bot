package com.uniswap.lab.core.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.cex.CexTradeClient
import com.uniswap.lab.cex.OkxTradeClient
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import java.util.concurrent.TimeUnit

@Configuration
class BlockchainConfig {

    @Value("\${blockchain.rpc-url:}")
    private lateinit var rpcUrl: String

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
            log.info("[NET] Conectado ao RPC: {} | Chain ID: {}", rpcUrl, chainId)
        } catch (e: Exception) {
            log.error("[NET] Falha ao consultar Chain ID no RPC: {} — {}", rpcUrl, e.message)
        }

        return web3j
    }

    @Bean
    fun credentials(): Credentials {
        val creds = Credentials.create(privateKey)
        log.info("[AUTH] Iniciando bot com a carteira: {}", creds.address)
        return creds
    }
}
