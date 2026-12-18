package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.g.spi.JavaScript
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Status
import tools.jackson.databind.JsonNode
import java.util.function.Predicate

/** An Action can delegate to a ProgrammingEnvironment or supply its own sandbox. */
interface CodeModeSupport {
    val sandbox: ServiceSandbox

    fun OperationContext.codeMode(): CodeModeInvocation = CodeMode.using(this, sandbox)
}

/** A configured environment sets the maximum visibility. An explicit selection can narrow it. */
class CodeModeInvocation internal constructor(
    private val author: CodeMode,
    private val sandbox: ServiceSandbox,
    private val catalog: ServiceCatalog,
    // null is the standalone API. An empty map means the entire registered environment.
    private val selections: Map<String, ServiceCatalog>? = null,
    private val language: ServiceLanguage = JavaScript,
) {
    fun withServices(vararg services: Any) = if (selections == null) withServices(ServiceCatalog.of(*services))
        else select("services") { it.select(services) }

    fun withServices(services: Iterable<Any>) = withServices(*services.toList().toTypedArray())

    fun withServices(catalog: ServiceCatalog): CodeModeInvocation {
        require(selections == null) { "Select registered instances within a programming environment" }
        return CodeModeInvocation(author, sandbox, catalog, language = language)
    }

    fun withLanguage(language: ServiceLanguage) = CodeModeInvocation(author, sandbox, catalog, selections, language)

    fun withBlackboard(vararg facts: String) = named("blackboard", facts)
    fun withTools(vararg tools: String) = named("tools", tools)
    fun withKnowledge(vararg operations: String) = named("knowledge", operations)
    fun withAi(vararg operations: String) = named("ai", operations)
    fun withActions(vararg actions: String) = named("actions", actions)
    fun withAgents(vararg agents: String) = named("agents", agents)

    private fun named(namespace: String, names: Array<out String>) =
        select(namespace) { it.select(namespace, names.toSet()) }

    /** Different namespaces compose. Repeating a selector can only narrow its previous selection. */
    private fun select(namespace: String, narrow: (ServiceCatalog) -> ServiceCatalog): CodeModeInvocation {
        val current = requireNotNull(selections) { "Configure a programming environment for framework selectors" }
        val selected = narrow(current[namespace] ?: catalog)
        return CodeModeInvocation(author, sandbox, catalog, current + (namespace to selected), language)
    }

    private fun selectedCatalog(): ServiceCatalog =
        if (selections.isNullOrEmpty()) catalog else ServiceCatalog.combine(selections.values)

    /** Select the transaction boundary without expanding the set of available operations. */
    fun transactional() = CodeModeInvocation(author, sandbox.transactional(), catalog, selections, language)

    fun allowWrite(operation: String, authorize: Predicate<JsonNode>): CodeModeInvocation {
        require(selections == null) { "Configure write grants on the programming environment" }
        return withServices(catalog.allowWrite(operation, authorize))
    }

    inline fun <reified O : Any> run(task: String, assessment: ServiceAssessment<Unit, O>): Outcome<O> =
        run(task, O::class.java, assessment)

    /** One attempt. The caller keeps the program, status and host receipts even after worker loss. */
    fun <O : Any> run(task: String, output: Class<O>, assessment: ServiceAssessment<Unit, O>): Outcome<O> =
        execute(task, ServiceEnvironment(selectedCatalog(), Unit::class.java, output).withLanguage(language).withAssessment(assessment))

    inline fun <reified O : Any> createObject(task: String): O = createObject(task, O::class.java)

    /** Return only an accepted typed value. Keep the complete outcome for diagnostics on failure. */
    fun <O : Any> createObject(task: String, output: Class<O>): O {
        // A shared environment may support both investigations and explicitly assessed mutations.
        val reads = if (selections == null) catalog else selectedCatalog().readOnly()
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
