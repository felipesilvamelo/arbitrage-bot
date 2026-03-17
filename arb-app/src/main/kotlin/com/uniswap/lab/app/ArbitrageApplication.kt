package com.uniswap.lab.app

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableAsync
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication(scanBasePackages = ["com.uniswap.lab"])
@EnableScheduling
@EnableAsync(proxyTargetClass = true)
class ArbitrageApplication

fun main(args: Array<String>) {
    runApplication<ArbitrageApplication>(*args)
}
