package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.core.Action as RegisteredAction

/**
 * Exact catalog operations and approved metadata rows for a directly declared @Action.
 * A class declaration is both the default and the maximum for its Actions. An Action
 * declaration selects a complete subset. Bind with ProgrammingEnvironment.forAgent.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeScope(
    vararg val value: String,
    val actions: Array<String> = [],
    val agents: Array<String> = [],
)

internal fun CodeModeScope.project(catalog: ServiceCatalog): ServiceCatalog = ServiceCatalog.combine(listOf(
    catalog.operations(value.toSet()),
    catalog.metadata("actions", actions.toSet()),
    catalog.metadata("agents", agents.toSet()),
))

/** Embabel's default method naming convention. Never load a class from an operation name. */
internal class AgentScopes(type: Class<*>) {
    private val name = requireNotNull(type.getDeclaredAnnotation(Agent::class.java)) {
        "Bind code mode to an @Agent class"
    }.name.ifBlank { type.simpleName }

    private val scopes: Map<String, CodeModeScope?>

    init {
        val ceiling = type.getDeclaredAnnotation(CodeModeScope::class.java)?.validated()
        val actions = mutableMapOf<String, CodeModeScope?>()
        for (method in type.declaredMethods) {
            if (method.isBridge || method.isSynthetic) continue
            val scope = method.getDeclaredAnnotation(CodeModeScope::class.java)?.validated()
            if (!method.isAnnotationPresent(Action::class.java)) {
                require(scope == null) { "@CodeModeScope requires an @Action on ${method.name}" }
                continue
            }
            val id = "${type.name}.${method.name.substringBefore('$')}"
            require(id !in actions) { "Ambiguous Action $id" }
            if (ceiling != null && scope != null) {
                require(scope.value.all { it in ceiling.value } && scope.actions.all { it in ceiling.actions } &&
                    scope.agents.all { it in ceiling.agents }) { "Action $id exceeds its agent's code mode scope" }
            }
            actions[id] = scope ?: ceiling
        }
        scopes = actions
    }

    fun forAction(context: OperationContext): CodeModeScope? {
        val agent = context.agentProcess.agent
        val action = context.operation
        require(action is RegisteredAction && agent.name == name && action.name in scopes &&
            agent.actions.singleOrNull { it.name == action.name } === action) {
            "Expected a registered Action of $name using the default method name"
        }
        return scopes[action.name]
    }

    private fun CodeModeScope.validated(): CodeModeScope {
        val names = value.toList() + actions + agents
        require(names.isNotEmpty() && names.none { it.isBlank() }) { "Declare a nonempty code mode scope" }
        return this
    }
}
