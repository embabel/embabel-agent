package com.embabel.agent.codemode.prototype.f.spi

/**
 * A trusted, explicitly selected engine for a closed calculation. Only source and projected JSON
 * cross this SPI. The implementation enforces its own resource and language restrictions, returns
 * one JSON value, and must never expose host objects or fall back to another execution engine.
 */
fun interface ValueEvaluator {
    fun evaluate(source: String, inputJson: String): String
}
