package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.common.OperationContext

data class ActionInfo(
    val name: String,
    val description: String,
    val inputs: List<String>,
    val outputs: List<String>,
    val preconditions: List<String>,
)

data class AgentInfo(val name: String, val description: String)

/** Describe approved public operations. The planner still determines which Actions may run. */
@CodeModeService(name = "actions", description = "Public Action metadata, without execution authority")
class ActionCatalog(private val context: OperationContext, approved: Set<String>) {
    private val approved = approved.toSet()

    internal fun select(names: Set<String>): ActionCatalog {
        require(approved.containsAll(names)) { "Action outside the programming environment" }
        return ActionCatalog(context, names)
    }

    @CodeModeRead("List approved actions with input and output types and declared preconditions", maxCalls = 1)
    fun list(): List<ActionInfo> = context.agentPlatform().actions
        .filter { it.name in approved }
        .sortedBy { it.name }
        .map { action ->
            ActionInfo(
                action.name, action.description,
                action.inputs.map { it.value }.sorted(), action.outputs.map { it.value }.sorted(),
                action.preconditions.map { "${it.key}=${it.value}" }.sorted(),
            )
        }
}

@CodeModeService(name = "agents", description = "Other agents available for a proposed handoff")
class AgentCatalog(private val context: OperationContext, approved: Set<String>) {
    private val approved = approved.toSet()

    internal fun select(names: Set<String>): AgentCatalog {
        require(approved.containsAll(names)) { "Agent outside the programming environment" }
        return AgentCatalog(context, names)
    }

    @CodeModeRead("List approved agent names and descriptions without starting another process", maxCalls = 1)
    fun list(): List<AgentInfo> = context.agentPlatform().agents()
        .filter { it.name in approved && it.name != context.agentProcess.agent.name }
        .sortedBy { it.name }
        .map { AgentInfo(it.name, it.description) }
}
