package com.embabel.agent.codemode.prototype.sandbox.api

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.usecases.FlowLog

/**
 * Obtains one draft from a fresh runner in a dedicated Action. Keep that Action free of tools,
 * sensitive prompt contributors and private task data. Only the sandbox receives the input.
 */
class CodeMode @JvmOverloads constructor(
    private val context: OperationContext,
    private val sandbox: Sandbox,
    private val log: FlowLog? = null,
) {
    fun <I : Any, O : Any> generateAndRun(contract: ProgramContract<I, O>, task: String, input: I): Outcome<O> {
        sandbox.preflight(contract)?.let { return it }
        require(contract.languageId == JAVASCRIPT_ABI) { "This author only supports JavaScript contracts" }
        val author = context.promptRunner()
        require(context.toolGroups.isEmpty() && author.toolGroups.isEmpty() && author.toolObjects.isEmpty()
            && author.messages.isEmpty() && author.images.isEmpty()) {
            "Use a dedicated authoring Action without tools or prior messages"
        }
        val prompt = buildString {
            appendLine("Write the source of one synchronous JavaScript function main(input, host).")
            appendLine("Use ES5 syntax, var, arrays, loops and plain objects. No imports, promises, async or Markdown.")
            appendLine("Task: $task")
            appendLine("Input: ${contract.entry}")
            appendLine("Return: ${contract.result}")
            if (contract.operations.isEmpty()) {
                appendLine("There are no host operations.")
            } else {
                appendLine("Use host.call(name, args) synchronously. Each reply is {kind:'ok',value:...} or {kind:'withheld'|'denied'|'failed'}.")
                appendLine("The signatures describe value for kind 'ok'. Do not invent missing evidence.")
                for (op in contract.operations) {
                    appendLine("host.call('${op.name}', args) up to ${op.maxCalls} times. ${op.signature}")
                }
            }
        }
        log?.existing("PromptRunner.createObject", "request Draft with task and contract only")
        val draft = author.createObject(prompt, Draft::class.java)
        return sandbox.run(contract, Program.supplied(contract, draft.source), input)
    }
}

/** A tool-free Action can draft a calculation before the host supplies the projected data. */
class ValueCodeMode(private val context: OperationContext) {
    fun write(sandbox: ValueSandbox<*>, task: String): Program {
        require(sandbox.canAuthor()) { "Authoring refused" }
        val author = context.promptRunner()
        require(context.toolGroups.isEmpty() && author.toolGroups.isEmpty() && author.toolObjects.isEmpty()
            && author.messages.isEmpty() && author.images.isEmpty()) {
            "Use a dedicated authoring Action without tools or prior messages"
        }
        val prompt = """
            Write only source code. No Markdown, imports, host calls, I/O or explanatory text.
            ${sandbox.instructions}
            Task: $task
        """.trimIndent()
        return sandbox.program(author.createObject(prompt, Draft::class.java).source)
    }
}
