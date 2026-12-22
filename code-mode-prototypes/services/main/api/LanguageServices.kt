package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.codemode.prototype.services.spi.LanguageServer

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
    data object TypeChecked : Passed

    /** Positions are one-based when the checker supplies them. */
    data class Rejected(val message: String, val line: Int? = null, val column: Int? = null) : SourceCheck
}

/** Only a checked draft can carry executable source. Compilers return their emitted code here. */
sealed interface Preparation {
    val check: SourceCheck
    data class Ready(val source: String, override val check: SourceCheck.Passed) : Preparation
    data class Invalid(val diagnostic: SourceCheck.Rejected) : Preparation {
        override val check get() = diagnostic
    }
    data object Unavailable : Preparation {
        override val check = SourceCheck.Unavailable
    }

    companion object {
        @JvmStatic fun checked(source: String, check: SourceCheck): Preparation = when (check) {
            is SourceCheck.Passed -> Ready(source, check)
            is SourceCheck.Rejected -> Invalid(check)
            SourceCheck.Unavailable -> Unavailable
        }
    }
}

/** Scoped language services for one immutable selection. No worker, receiver or host port. */
interface LanguageServices {
    val schema: ServiceSchema
    val instructions: String
    val signatures: List<ServiceSignature>
    fun complete(prefix: String): List<ServiceSignature>
    fun check(source: String): SourceCheck
    fun prepare(source: String): Preparation
}

internal class ScopedLanguageServices(
    private val server: LanguageServer,
    override val schema: ServiceSchema,
) : LanguageServices {
    override val instructions: String by lazy { server.instructions(schema) }
    override val signatures: List<ServiceSignature> by lazy {
        java.util.List.copyOf(schema.functions.map { ServiceSignature(server.callForm(it), it) })
    }

    override fun complete(prefix: String) = signatures.filter {
        it.call.startsWith(prefix) || it.function.operation.startsWith(prefix)
    }

    override fun check(source: String) = prepare(source).check
    override fun prepare(source: String): Preparation {
        // Check input size before handing a generated draft to an in-process parser.
        if (source.length > 16_384 || source.toByteArray().size > 16_384) {
            return Preparation.Invalid(SourceCheck.Rejected("Draft exceeds 16 KiB"))
        }
        return server.prepare(source, schema)
    }
}

/** Opt in to required checks. A repair is another authoring turn before the first execution. */
class DraftChecks @JvmOverloads constructor(val server: LanguageServer, val maxRepairs: Int = 0) {
    init { require(maxRepairs in 0..3) { "Choose zero to three draft repairs" } }
}

class DraftRejectedException(val diagnostic: SourceCheck.Rejected, val drafts: Int) :
    IllegalArgumentException("Source rejected after $drafts draft(s)")
