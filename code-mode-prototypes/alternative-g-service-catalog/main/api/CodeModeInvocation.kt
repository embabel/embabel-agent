package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.f.api.Assessment
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.g.spi.JavaScript
import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import tools.jackson.databind.JsonNode
import java.util.function.Predicate

/** Delegation adds only the invocation entry point to an Action's public API. */
fun interface CodeModeSupport {
    fun OperationContext.codeMode(): CodeModeInvocation

    companion object {
        @JvmStatic
        fun using(sandbox: ServiceSandbox) = CodeModeSupport { CodeMode.using(this, sandbox) }
    }
}

/** Fluent calls have no separate input DTO. Java callers can assess just the candidate and its evidence. */
fun interface ResultAssessment<O : Any> {
    fun assess(result: O, calls: List<ServiceCall>): Assessment<O>
}

/** A configured environment sets the maximum visibility. Each selection returns a new invocation. */
class CodeModeInvocation internal constructor(
    private val author: CodeMode,
    private val sandbox: ServiceSandbox,
    private val catalog: ServiceCatalog? = null,
    private val language: ServiceLanguage = JavaScript,
    private val registered: Boolean = false,
    private val selections: Map<String, ServiceCatalog> = emptyMap(),
    private val allApproved: Boolean = false,
) {
    private fun next(
        sandbox: ServiceSandbox = this.sandbox,
        catalog: ServiceCatalog? = this.catalog,
        language: ServiceLanguage = this.language,
        selections: Map<String, ServiceCatalog> = this.selections,
        allApproved: Boolean = this.allApproved,
    ) = CodeModeInvocation(author, sandbox, catalog, language, registered, selections, allApproved)

    /** The explicit path can install receivers once. Further selections reuse the original bindings and grants. */
    fun withServices(vararg services: Any) = if (catalog == null) withServices(ServiceCatalog.of(*services))
        else select("services") { it.select(services) }

    fun withServices(services: Iterable<Any>) = withServices(*services.toList().toTypedArray())

    fun withServices(catalog: ServiceCatalog): CodeModeInvocation {
        require(this.catalog == null) { "The catalog is already bound. Select receivers or start a new invocation" }
        return next(catalog = catalog)
    }

    fun withLanguage(language: ServiceLanguage) = next(language = language)

    /** Opt into the factory's entire current view. A prior restriction cannot be undone. */
    fun withAllApproved(): CodeModeInvocation {
        require(registered && selections.isEmpty()) { "Choose the full registered catalog before selecting a subset" }
        return next(allApproved = true)
    }

    fun withOperations(vararg names: String) = select("operations") { it.operations(names.toSet()) }
    fun withActions(vararg actions: String) = metadata("actions", actions)
    fun withAgents(vararg agents: String) = metadata("agents", agents)

    private fun metadata(namespace: String, names: Array<out String>): CodeModeInvocation {
        require(registered) { "Configure a programming environment for platform metadata" }
        return select(namespace) { it.metadata(namespace, names.toSet()) }
    }

    private fun select(group: String, narrow: (ServiceCatalog) -> ServiceCatalog): CodeModeInvocation {
        val available = requireNotNull(catalog) { "Select services or supply a registered environment first" }
        // An explicit catalog is the first receiver selection, including grants made before narrowing.
        val current = if (!registered && selections.isEmpty()) mapOf("services" to available) else selections
        val previous = current[group]
        val selected = narrow(previous ?: available)
        // Restrict both the existing groups and future selectors. Neither order can restore a sibling grant.
        val removed = previous?.functions.orEmpty().mapTo(mutableSetOf()) { it.operation }
        removed.removeAll(selected.functions.map { it.operation }.toSet())
        if (group == "operations") removed.addAll(available.siblingsOf(selected))
        val remaining = current.mapValues { it.value.excluding(removed) }
        return next(catalog = available.excluding(removed), selections = remaining + (group to selected))
    }

    private fun selectedCatalog(): ServiceCatalog {
        if (selections.isNotEmpty()) return ServiceCatalog.combine(selections.values)
        check(!registered || allApproved) { "Select a scope or explicitly call withAllApproved() before authoring" }
        return catalog ?: ServiceCatalog.of()
    }

    /** Select the transaction boundary without expanding the set of available operations. */
    fun transactional() = next(sandbox = sandbox.transactional())

    fun allowWrite(operation: String, authorize: Predicate<JsonNode>): CodeModeInvocation {
        require(!registered) { "Configure write grants on the programming environment" }
        require(selections.isEmpty()) { "Grant writes on the initial catalog before narrowing it" }
        return next(catalog = requireNotNull(catalog) { "Select services before granting writes" }.allowWrite(operation, authorize))
    }

    inline fun <reified O : Any> run(task: String, assessment: ServiceAssessment<Unit, O>): Outcome<O> =
        run(task, O::class.java, assessment)

    fun <O : Any> run(task: String, output: Class<O>, assessment: ResultAssessment<O>): Outcome<O> =
        run(task, output) { _, candidate, calls -> assessment.assess(candidate, calls) }

    /** One attempt. The caller keeps the program, status and host receipts even after worker loss. */
    fun <O : Any> run(task: String, output: Class<O>, assessment: ServiceAssessment<Unit, O>): Outcome<O> =
        execute(task, ServiceEnvironment(selectedCatalog(), Unit::class.java, output).withLanguage(language).withAssessment(assessment))

    inline fun <reified O : Any> createObject(task: String): O = createObject(task, O::class.java)

    /** Both entry points expose reads only here. Assessed run is the fluent write boundary. */
    fun <O : Any> createObject(task: String, output: Class<O>): O {
        val reads = selectedCatalog().readOnly()
        val outcome = execute(task, ServiceEnvironment(reads, Unit::class.java, output).withLanguage(language))
        if (outcome.status != Status.ACCEPTED) throw CodeModeException(outcome)
        return checkNotNull(outcome.value)
    }

    private fun <O : Any> execute(task: String, environment: ServiceEnvironment<Unit, O>): Outcome<O> {
        sandbox.preflight(environment)?.let { return it }
        val program = sandbox.author { author.write(environment, task) }
        return sandbox.run(environment, program, Unit)
    }
}

class CodeModeException(val outcome: Outcome<*>) : IllegalStateException("Code mode ended with ${outcome.status}")
