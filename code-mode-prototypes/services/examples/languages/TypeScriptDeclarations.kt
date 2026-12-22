package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceSchema

/** Emit declarations from the selected catalog. Descriptions belong only in the author prompt. */
internal fun ServiceSchema.typeScriptDeclarations(): String = buildString {
    appendLine("type Input = ${typeScriptType(input)};")
    appendLine("type Report = ${typeScriptType(result)};")
    for ((service, methods) in functions.groupBy { it.service }) {
        // The catalog already excludes JS keywords, input, main and host.
        require(service !in setOf("Input", "Report", "globalThis")) { "Reserved TypeScript binding: $service" }
        appendLine("declare const ${identifier(service)}: {")
        for (method in methods) {
            val args = method.parameters.joinToString(", ") { "${identifier(it.name)}: ${typeScriptType(it.type)}" }
            appendLine("  readonly ${identifier(method.name)}: ($args) => ${typeScriptType(method.returns)};")
        }
        appendLine("};")
    }
}

private val namePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")

private fun identifier(name: String): String {
    require(namePattern.matches(name)) { "Invalid TypeScript identifier" }
    return name
}

// Consume the wire grammar in type position only. A field called integer must keep its name.
private fun typeScriptType(signature: String): String {
    var pos = 0
    fun consume(token: String): Boolean {
        if (!signature.startsWith(token, pos)) return false
        pos += token.length
        return true
    }
    fun name(): String {
        val match = requireNotNull(namePattern.matchAt(signature, pos)) { "Expected a wire name" }
        pos += match.value.length
        return match.value
    }
    fun type(): String {
        val base = if (consume("{")) {
            val fields = mutableListOf<String>()
            if (!consume("}")) {
                do {
                    val key = name()
                    require(consume(": "))
                    fields += "$key: ${type()}"
                } while (consume(", "))
                require(consume("}"))
            }
            fields.joinToString(", ", "{", "}")
        } else when (val scalar = name()) {
            "integer" -> "number"
            "boolean", "number", "string" -> scalar
            else -> throw IllegalArgumentException("Unsupported wire type")
        }
        val start = pos
        while (consume("[]")) { /* consume each array dimension */ }
        return base + signature.substring(start, pos)
    }
    return type().also { require(pos == signature.length) { "Unexpected wire type suffix" } }
}
