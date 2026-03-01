package com.uniswap.lab.core.config

import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import java.util.concurrent.TimeUnit

@Configuration
class BlockchainConfig {

    @org.springframework.beans.factory.annotation.Value("\${blockchain.rpc-url:}")
    private lateinit var rpcUrl: String

    @org.springframework.beans.factory.annotation.Value("\${blockchain.private-key}")
    private lateinit var privateKey: String

    @org.springframework.beans.factory.annotation.Value("\${blockchain.router-address}")
    private lateinit var routerV2Address: String


    private val log = LoggerFactory.getLogger(BlockchainConfig::class.java)

    @Bean
    fun routerV2Address(): String = routerV2Address
    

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
