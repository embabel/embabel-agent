package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.codemode.Assessment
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
    private val pipeline: CodeModePipeline = CodeModePipeline(),
) : CodeMode() {
    private fun next(
        sandbox: ServiceSandbox = this.sandbox,
        catalog: ServiceCatalog? = this.catalog,
        language: ServiceLanguage = this.language,
        selections: Map<String, ServiceCatalog> = this.selections,
        allApproved: Boolean = this.allApproved,
    ) = CodeModeInvocation(author, sandbox, catalog, language, registered, selections, allApproved, checks, pipeline)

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
        return execute(task, output, selectedCatalog(), assessment)
    }

    override fun <O : Any> createObject(task: String, output: Class<O>): O {
        val outcome = execute(task, output, selectedCatalog().readOnly(), null)
        if (outcome.status != Status.ACCEPTED) throw CodeModeException(outcome)
        return checkNotNull(outcome.value)
    }

    private fun <O : Any> execute(
        task: String, output: Class<O>, selection: ServiceCatalog, assessment: ResultAssessment<O>?,
    ): Outcome<O> {
        val started = System.nanoTime()
        var drafts = 0
        var outcome: Outcome<*>? = null
        try {
            val base = ServiceEnvironment(selection, Unit::class.java, output).withLanguage(language)
            // Combine the checks once. Replacing an existing assessment could silently drop write evidence.
            val environment = base.withAssessment { _, candidate, calls ->
                val assessed = if (assessment == null) Assessment.Supported(candidate)
                    else checkNotNull(assessment.assess(candidate, calls))
                pipeline.release(output, assessed) { base.snapshotResult(it, sandbox.policy) }
            }
            sandbox.preflight(environment)?.let { refusal ->
                outcome = refusal
                return refusal
            }
            if (selection.functions.any { it.isWrite } && pipeline.sanitizes(output)) {
                return Outcome<O>(Status.REFUSED, null, null,
                    listOf("Result sanitizers require a read-only selection"), emptyList()).also { outcome = it }
            }
            val program = sandbox.author {
                author.write(environment, task, checks, pipeline) { number ->
                    // A correction discloses the selected schema and previous draft to the model again.
                    if (number > 1) sandbox.preflight(environment)?.let {
                        outcome = it
                        throw CodeModeException(it)
                    }
                    drafts = number
                }
            }
            return sandbox.run(environment, program, Unit).also { outcome = it }
        } finally {
            val terminal = outcome
            pipeline.report(CodeModeReport(language.id, drafts, terminal?.receipts?.size ?: 0,
                System.nanoTime() - started, terminal?.status, terminal?.writeMayHaveRun))
        }
    }
}

class CodeModeException(val outcome: Outcome<*>) : IllegalStateException("Code mode ended with ${outcome.status}")
