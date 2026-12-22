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
    sealed interface Passed : SourceCheck
    data object SyntaxChecked : Passed
    /** Direct calls only. A runtime value can still have the wrong type. */
    data object CallsChecked : Passed
    data object TypeChecked : Passed
    /** A compiler may supply different executable text for this runtime ABI. */
    data class Compiled(val source: String) : Passed

    /** Positions are one-based when the checker supplies them. */
    data class Rejected(val message: String, val line: Int? = null, val column: Int? = null) : SourceCheck
}

/** Bound to one selected schema. Editor protocols stay inside adapters. */
class LanguageServices internal constructor(
    private val language: ServiceLanguage,
    val schema: ServiceSchema,
) {
    val instructions: String by lazy { language.instructions(schema) }
    val signatures: List<ServiceSignature> by lazy {
        java.util.List.copyOf(schema.functions.map { ServiceSignature(language.callForm(it), it) })
    }

    fun complete(prefix: String) = signatures.filter {
        it.call.startsWith(prefix) || it.function.operation.startsWith(prefix)
    }

    fun check(source: String): SourceCheck {
        if (source.length > 16_384 || source.toByteArray().size > 16_384) {
            return SourceCheck.Rejected("Draft exceeds 16 KiB")
        }
        return language.check(source, schema)
    }
}

/** Opt in to required checks. A repair is another authoring turn before the first execution. */
class DraftChecks @JvmOverloads constructor(val maxRepairs: Int = 0) {
    init { require(maxRepairs in 0..3) { "Choose zero to three draft repairs" } }
}

class DraftRejectedException(val diagnostic: SourceCheck.Rejected, val drafts: Int) :
    IllegalArgumentException("Source rejected after $drafts draft(s)")
