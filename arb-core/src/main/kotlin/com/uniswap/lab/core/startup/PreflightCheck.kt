package com.uniswap.lab.core.startup

enum class CheckSeverity { CRITICAL, WARNING }

data class CheckResult(
    val checkName: String,
    val passed: Boolean,
    val message: String,
    val severity: CheckSeverity = CheckSeverity.CRITICAL,
)

interface PreflightCheck {
    val name: String
    val severity: CheckSeverity get() = CheckSeverity.CRITICAL
    fun run(): CheckResult
}
