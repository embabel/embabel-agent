package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.codemode.CodeMode
import com.embabel.agent.api.codemode.ResultAssessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import tools.jackson.databind.JsonNode
import java.util.function.Predicate
import kotlin.reflect.KFunction

/** A configured environment sets the maximum visibility. Each selection returns a new invocation. */
class CodeModeInvocation internal constructor(
    private val author: ServicePrograms,
    private val sandbox: ServiceSandbox,
    private val catalog: ServiceCatalog? = null,
    private val language: ServiceLanguage = sandbox.defaultLanguage,
    private val registered: Boolean = false,
    private val selections: Map<String, ServiceCatalog> = emptyMap(),
    private val allApproved: Boolean = false,
    private val checks: DraftChecks? = null,
) : CodeMode() {
    private fun next(
        sandbox: ServiceSandbox = this.sandbox,
        catalog: ServiceCatalog? = this.catalog,
        language: ServiceLanguage = this.language,
        selections: Map<String, ServiceCatalog> = this.selections,
        allApproved: Boolean = this.allApproved,
    ) = CodeModeInvocation(author, sandbox, catalog, language, registered, selections, allApproved, checks)

    /** The explicit path can install receivers once. Further selections reuse the original bindings and grants. */
    override fun withServices(vararg services: Any) = if (catalog == null) withServices(ServiceCatalog.of(*services))
        else select("services") { it.select(services) }

    override fun withServices(services: Iterable<Any>) = withServices(*services.toList().toTypedArray())

    fun withServices(catalog: ServiceCatalog): CodeModeInvocation {
        require(this.catalog == null) { "The catalog is already bound. Select receivers or start a new invocation" }
        return next(catalog = catalog)
    }

    fun withLanguage(language: ServiceLanguage) = next(language = language)

    /** Opt into the factory's entire current view. A prior restriction cannot be undone. */
    override fun withAllApproved(): CodeModeInvocation {
        require(registered && selections.isEmpty()) { "Choose the full registered catalog before selecting a subset" }
        return next(allApproved = true)
    }

    /** Views and unbound method references narrow the same group. */
    override fun withViews(vararg types: Class<*>) = select("operations") { it.views(types.toSet()) }

    override fun withOperations(vararg methods: KFunction<*>) = select("operations") { it.operations(methods.toSet()) }
    override fun withActions(vararg actions: String) = metadata("actions", actions)
    override fun withAgents(vararg agents: String) = metadata("agents", agents)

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
    override fun transactional() = next(sandbox = sandbox.transactional())

    fun allowWrite(operation: KFunction<*>, authorize: Predicate<JsonNode>) = grant { it.allowWrite(operation, authorize) }

    fun allowWrite(view: Class<*>, authorize: Predicate<JsonNode>) = grant { it.allowWrite(view, authorize) }

    private fun grant(allow: (ServiceCatalog) -> ServiceCatalog): CodeModeInvocation {
        require(!registered) { "Configure write grants on the programming environment" }
        require(selections.isEmpty()) { "Grant writes on the initial catalog before narrowing it" }
        return next(catalog = allow(requireNotNull(catalog) { "Select services before granting writes" }))
    }

    /** One attempt. Retain the program, status and host receipts even after worker loss. */
    override fun <O : Any> run(task: String, output: Class<O>, assessment: ResultAssessment<O>): Outcome<O> {
        val environment = ServiceEnvironment(selectedCatalog(), Unit::class.java, output)
            .withLanguage(language)
            .withAssessment { _, candidate, calls -> assessment.assess(candidate, calls) }
        return execute(task, environment)
    }

    /** Both entry points expose reads only here. Assessed run is the fluent write boundary. */
    override fun <O : Any> createObject(task: String, output: Class<O>): O {
        val reads = selectedCatalog().readOnly()
        val outcome = execute(task, ServiceEnvironment(reads, Unit::class.java, output).withLanguage(language))
        if (outcome.status != Status.ACCEPTED) throw CodeModeException(outcome)
        return checkNotNull(outcome.value)
    }

    private fun <O : Any> execute(task: String, environment: ServiceEnvironment<Unit, O>): Outcome<O> {
        sandbox.preflight(environment)?.let { return it }
        val program = sandbox.author {
            author.write(environment, task, checks) {
                // A correction discloses the selected schema and previous draft to the model again.
                sandbox.preflight(environment)?.let { throw CodeModeException(it) }
            }
        }
        return sandbox.run(environment, program, Unit)
    }
}

class CodeModeException(val outcome: Outcome<*>) : IllegalStateException("Code mode ended with ${outcome.status}")
