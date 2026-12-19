package com.embabel.agent.codemode.prototype.sandbox.api

import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder

/** Preserve the original numeric value until the host has checked conversion to its declared type. */
internal object SandboxJson {
    private const val MAX_DECIMAL_SCALE = 8192
    val mapper = jacksonMapperBuilder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build()

    fun parse(text: String): JsonNode? {
        if (!Charsets.UTF_8.newEncoder().canEncode(text)) return null
        return try {
            mapper.readTree(text)?.takeIf { !it.isMissingNode && validValues(it) }
        } catch (_: tools.jackson.core.JacksonException) {
            null
        } catch (_: NumberFormatException) {
            // Jackson's BigDecimal decoder reports out-of-range exponents directly.
            null
        }
    }

    // A short exponent can imply enormous decimal expansion. Escapes can decode to lone surrogates
    // even when the wire text itself is valid UTF-8.
    private fun validValues(root: JsonNode): Boolean {
        val encoder = Charsets.UTF_8.newEncoder()
        val pending = ArrayDeque<JsonNode>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            when {
                node.isContainer -> {
                    if (node.isObject && !node.propertyNames().all(encoder::canEncode)) return false
                    pending.addAll(node.values())
                }
                node.isString && !encoder.canEncode(node.stringValue()) -> return false
                node.isFloatingPointNumber -> {
                    if (node.decimalValue().scale() !in -MAX_DECIMAL_SCALE..MAX_DECIMAL_SCALE) return false
                }
            }
        }
        return true
    }
}
