package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.core.Action
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.test.integration.ScriptedLlmOperations
import com.embabel.chat.Message
import java.nio.file.Path

/** Observe the actual author boundary, independent of the sandbox's transaction assertions. */
internal class EnvironmentModel(
    supplied: String,
    name: String,
    scratch: Path?,
    private val onDraft: () -> Unit = {},
) : LlmOperations by ScriptedLlmOperations() {
    private val live = scratch?.let { dir ->
        System.getenv("CODE_MODE_ENV_AUTHOR")?.takeIf { it.isNotBlank() }?.let {
            LiveAuthor(Path.of(it), dir, Path.of("target", "live-$name"))
        }
    }
    private val delegate: LlmOperations = live ?: ScriptedLlmOperations().returnObject(Draft(supplied))
    private val classifier = ScriptedLlmOperations().returnObject(Diagnosis("high"))
    val label = if (scratch == null) "local" else if (live == null) "remote" else "remote-live"
    val prompts = mutableListOf<String>()
    val classifications = mutableListOf<String>()
    lateinit var source: String

    override fun <O> createObject(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        agentProcess: AgentProcess,
        action: Action?,
    ): O {
        check(interaction.tools.isEmpty() && interaction.toolGroups.isEmpty())
        val prompt = messages.joinToString("\n") { it.content }
        if (outputClass == Diagnosis::class.java) {
            check(classifications.isEmpty())
            classifications.add(prompt)
            return classifier.createObject(messages, interaction, outputClass, agentProcess, action)
        }
        check(outputClass == Draft::class.java && prompts.isEmpty())
        prompts.add(prompt)
        onDraft()
        return delegate.createObject<O>(messages, interaction, outputClass, agentProcess, action).also {
            source = (it as Draft).source
            if (live != null) check(live.requests == 1 && source == live.source)
        }
    }
}
