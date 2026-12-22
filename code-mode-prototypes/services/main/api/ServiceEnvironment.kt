package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.codemode.prototype.sandbox.api.GuardedDispatch
import com.embabel.agent.codemode.prototype.sandbox.api.Operation
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.api.ProgramContract
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.api.Scope
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.services.spring.SpringAuthorization
import tools.jackson.databind.JsonNode
import java.util.function.BiPredicate

fun interface ServiceAssessment<I : Any, O : Any> {
    /** The input is reconstructed from the projection bound for this attempt. */
    fun assess(input: I, result: O, calls: List<ServiceCall>): Assessment<O>
}

/**
 * Describes the available functions before authoring and binds the managed receivers at execution.
 * The version belongs to the application. Bump it when business semantics change invisibly.
 */
class ServiceEnvironment<I : Any, O : Any> private constructor(
    private val catalog: ServiceCatalog,
    private val inputShape: WireType,
    private val resultShape: WireType,
    private val version: String,
    private val access: List<BiPredicate<String, JsonNode>>,
    private val assessment: ServiceAssessment<I, O>?,
    internal val language: ServiceLanguage = JavaScript,
) {
    @JvmOverloads
    constructor(catalog: ServiceCatalog, input: Class<I>, result: Class<O>, version: String = "1") :
        this(catalog, if (input == Unit::class.java) WireType.emptyInput() else WireType.of(input), WireType.of(result), version,
            emptyList(), null)

    /** All live checks must agree before dispatch and again before release. Each gets a private copy. */
    fun withAccess(check: BiPredicate<String, JsonNode>) =
        ServiceEnvironment(catalog, inputShape, resultShape, version, access + check, assessment, language)

    /** A write-enabled environment needs a host check of the business result. */
    fun withAssessment(check: ServiceAssessment<I, O>) =
        ServiceEnvironment(catalog, inputShape, resultShape, version, access, check, language)

    fun withLanguage(language: ServiceLanguage) =
        ServiceEnvironment(catalog, inputShape, resultShape, version, access, assessment, language)

    init {
        require(version.isNotBlank()) { "An application version is required" }
    }

    internal val schema = ServiceSchema(catalog.functions, inputShape.signature, resultShape.signature)

    val languageServices: LanguageServices by lazy {
        validate()
        LanguageServices(language, schema)
    }

    internal val contract = ProgramContract<I, O>(
        "${language.id}/$version",
        schema.input,
        schema.result,
        schema.functions.map { Operation(it.operation, it.declaration(), it.maxCalls, it.isWrite) },
        { request -> bind(request) },
        languageId = language.id,
        execution = language.execution,
    )

    internal fun validate() {
        language.validate(schema)
        require(assessment != null || schema.functions.none { it.isWrite }) {
            "Use withAssessment to verify write results against host evidence"
        }
    }

    /** Each predicate sees its own projection. Mutating a DTO cannot change the accepted result. */
    @Suppress("UNCHECKED_CAST")
    internal fun snapshotResult(value: O, policy: SandboxPolicy): (() -> O)? {
        val snapshot = resultShape.encode(value)
        if (!policy.fitsValue(snapshot.toString())) return null
        return { resultShape.decode(snapshot) as O }
    }

    fun program(source: String): Program {
        validate()
        return Program.supplied(contract, source)
    }

    fun describe(): String = buildString {
        appendLine("Input: ${contract.entry}")
        appendLine("Return: ${contract.result}")
        contract.operations.forEach { appendLine(it.signature) }
    }

    private fun bind(request: I) = object : Scope<O>, GuardedDispatch {
        override val input = inputShape.encode(request)
        // A caller may reuse its mutable request while the worker is running.
        @Suppress("UNCHECKED_CAST")
        private val assessmentInput = assessment?.let { inputShape.decode(input) as I }
        private val calls = mutableListOf<ServiceCall>()

        override fun read(operation: String, args: JsonNode) = dispatch(operation, args, false) { true }
        override fun write(operation: String, args: JsonNode) = dispatch(operation, args, true) { true }

        override fun dispatch(operation: String, args: JsonNode, isWrite: Boolean, enter: () -> Boolean): Reply {
            val submitted = args.deepCopy()
            fun authorized() = SpringAuthorization.allows { access.all { it.test(operation, submitted.deepCopy()) } }
            if (!authorized()) return Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION)
            val reply = catalog.invoke(operation, submitted, isWrite, enter)
            if (reply is Reply.Released) {
                if (!authorized()) return Reply.AuthorizationDenied(DenialPhase.AFTER_INVOCATION)
                calls += ServiceCall(operation, submitted, reply.value as JsonNode, isWrite)
            }
            return reply
        }

        override fun judge(result: JsonNode): Assessment<O> {
            if (!resultShape.accepts(result)) return Assessment.Rejected("Invalid result for ${resultShape.signature}")
            val candidate = try {
                @Suppress("UNCHECKED_CAST")
                resultShape.decodeOrNull(result) as O?
            } catch (_: ReflectiveOperationException) {
                null
            } ?: return Assessment.Rejected("Result rejected by its constructor")
            val check = assessment ?: return Assessment.Supported(candidate)
            return checkNotNull(check.assess(checkNotNull(assessmentInput), candidate, java.util.List.copyOf(calls)))
        }
    }
}

private fun ServiceFunction.declaration(): String = buildString {
    val args = parameters.joinToString(", ") { "${it.name}: ${it.type}" }
    if (isWrite) append("WRITE ")
    appendLine("$operation($args) -> $returns   [up to $maxCalls calls]")
    append("  $serviceDescription. $description")
    if (resultDescription.isNotBlank()) append("\n  Returns: $resultDescription")
    parameters.filter { it.description.isNotBlank() }.forEach { append("\n  ${it.name}: ${it.description}") }
}
