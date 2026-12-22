package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage

/** The catalog's immutable projection after selection. No receivers, grants or host port. */
class ServiceSchema internal constructor(
    val functions: List<ServiceFunction>,
    val input: String,
    val result: String,
)

/** The guest call form alongside the host's parameter, result, effect and budget metadata. */
data class ServiceSignature(val call: String, val function: ServiceFunction)

/** A successful source check says nothing about permission to execute or the business result. */
sealed interface SourceCheck {
    data object Unavailable : SourceCheck
    data object SyntaxChecked : SourceCheck
    data object TypeChecked : SourceCheck

    /** Positions are one-based when the checker supplies them. */
    data class Rejected(val message: String, val line: Int? = null, val column: Int? = null) : SourceCheck
}

/** Authoring support scoped to one language and one selected application schema. */
class LanguageServices internal constructor(
    private val language: ServiceLanguage,
    val schema: ServiceSchema,
) {
    val instructions: String by lazy { language.instructions(schema) }

    val signatures: List<ServiceSignature> by lazy {
        java.util.List.copyOf(schema.functions.map { ServiceSignature(language.callForm(it), it) })
    }

    /** Match a source prefix against the guest spelling or the qualified operation. */
    fun complete(prefix: String): List<ServiceSignature> = signatures.filter {
        it.call.startsWith(prefix) || it.function.operation.startsWith(prefix)
    }

    fun check(source: String): SourceCheck = language.check(source, schema)
}
