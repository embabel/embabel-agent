package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Program

/** Return source for inspection. The author receives signatures and a task, without executable services. */
class ServicePrograms(private val context: OperationContext) {
    companion object {
        /** Bind the Action's author to the application's chosen sandbox. Start with no services. */
        @JvmStatic
        fun using(context: OperationContext, sandbox: ServiceSandbox) =
            CodeModeInvocation(ServicePrograms(context), sandbox)
    }

    fun write(environment: ServiceEnvironment<*, *>, task: String): Program {
        environment.validate()
        val author = context.promptRunner()
        require(context.toolGroups.isEmpty() && author.toolGroups.isEmpty() && author.toolObjects.isEmpty()
            && author.messages.isEmpty() && author.images.isEmpty()) {
            "Use a dedicated authoring Action without tools or prior messages"
        }
        val prompt = buildString {
            appendLine(environment.language.instructions(environment.functions, environment.contract.entry, environment.contract.result))
            appendLine("Task: $task")
            append(environment.describe())
        }
        return environment.program(author.createObject(prompt, Draft::class.java).source)
    }
}
