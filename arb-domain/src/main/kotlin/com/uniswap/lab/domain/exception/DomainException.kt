package com.uniswap.lab.domain.exception

/**
 * Exceção de domínio para violações de regras de negócio.
 * Lançada por use cases quando invariantes de domínio são quebradas.
 */
class DomainException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
