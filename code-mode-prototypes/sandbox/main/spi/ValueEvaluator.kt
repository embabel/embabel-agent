package com.embabel.agent.codemode.prototype.sandbox.spi

/**
 * Trusted engine for a closed calculation. The source and original pre-checked JSON are the only
 * inputs. Enforce the selected language, numeric semantics and resource limits within the engine.
 * The host checks JSON syntax and byte ceilings but cannot impose a deadline on this synchronous
 * call. Never expose host objects, invoke services or fall back to another engine.
 *
 * Return exactly one JSON value. The literal "null" is JSON for the application to assess.
 * A missing Java return or an exception is an evaluation failure. Propagate interruption.
 */
fun interface ValueEvaluator {
    fun evaluate(source: String, inputJson: String): String
}
