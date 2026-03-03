package com.uniswap.lab.core.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.uniswap.lab.core.exchange.CoinbaseTradeClient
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

    @Value("\${coinbase.key-id:}")
    private lateinit var cbKeyId: String

    @Value("\${coinbase.private-key:}")
    private lateinit var cbPrivateKey: String

    private val log = LoggerFactory.getLogger(BlockchainConfig::class.java)

    @Bean
    fun routerV2Address(): String = routerV2Address

    @Bean
    fun coinbaseTradeClient(objectMapper: ObjectMapper): CoinbaseTradeClient {
        // O bot opera exclusivamente em modo hedge (CEX/DEX dual-leg).
        // Credenciais da Coinbase são obrigatórias — sem elas não há perna CEX.
        require(cbKeyId.isNotBlank()) {
            "coinbase.key-id não configurado. " +
            "Defina COINBASE_KEY_ID no .env (campo 'name' do JSON CDP da Coinbase)."
        }
        require(cbPrivateKey.isNotBlank()) {
            "coinbase.private-key não configurado. " +
            "Defina COINBASE_PRIVATE_KEY no .env (campo 'privateKey' PEM do JSON CDP da Coinbase, \\n escapado)."
        }
        log.info("[CEX] Inicializando CoinbaseTradeClient (keyId={}...)", cbKeyId.take(8))
        return CoinbaseTradeClient(cbKeyId, cbPrivateKey, objectMapper)
    }



    @Bean
    fun web3j(): Web3j {
        val httpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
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
